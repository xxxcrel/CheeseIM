package com.cheeseocean.im.postman.task;

import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ControlEventTypeEnum;
import com.cheeseocean.im.common.api.protocol.MessageSendRejectedProtocol;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.common.core.concurrent.DaemonThreadFactory;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import com.cheeseocean.im.postman.delivery.ControlNotificationDispatcherImpl;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 控制事件 outbox 的分片并发可靠在线投递补偿器。
 *
 * <p>在 Redis 可用时将 64 个 {@code cursorShard} 划分为多个分片桶，每桶独立持有分布式轮询租约与
 * 空扫退避状态并并发扫描，消除全局单锁串行瓶颈；无 Redis 时退回单桶串行扫描以兼容单测与最小环境。
 * 任何目标未能受理时会有限重试；达到上限后结束在线投递，离线客户端仍通过控制事件游标接口补齐。</p>
 *
 * @author xxxcrel
 */
@Component
@EnableScheduling
public class ControlEventDeliveryScheduler {

    private static final Logger log = CommonLoggers.POSTMAN;

    private static final int MAX_IDLE_SKIP_TICKS = 7;
    private static final String POLL_LOCK_KEY_PREFIX = "cheese_im:lock:control_event_delivery_poll:";
    private static final DefaultRedisScript<Long> RELEASE_LOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end return 0",
            Long.class);

    private final ConversationControlEventRepository controlEventRepository;
    private final ControlNotificationDispatcher controlNotificationDispatcher;
    private final ObjectMapper objectMapper;
    private final StringRedisTemplate redisTemplate;
    private final OnlineRouteService onlineRouteService;
    private final int batchSize;
    private final long claimLeaseMillis;
    private final int maxAttempts;
    private final long pollLockMillis;
    private final int bucketCount;
    private final int[] consecutiveEmptyPolls;
    private final int[] idleSkipsRemaining;
    private final ExecutorService bucketExecutor;

    @Autowired
    public ControlEventDeliveryScheduler(
            ConversationControlEventRepository controlEventRepository,
            ControlNotificationDispatcher controlNotificationDispatcher,
            ObjectMapper objectMapper,
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            ObjectProvider<OnlineRouteService> onlineRouteServiceProvider,
            @Value("${cheeseim.control-event.delivery.batch-size:100}") int batchSize,
            @Value("${cheeseim.control-event.delivery.claim-lease-ms:30000}") long claimLeaseMillis,
            @Value("${cheeseim.control-event.delivery.max-attempts:3}") int maxAttempts,
            @Value("${cheeseim.control-event.delivery.poll-lock-ms:5000}") long pollLockMillis,
            @Value("${cheeseim.control-event.delivery.poll-buckets:8}") int pollBuckets) {
        this(controlEventRepository, controlNotificationDispatcher, objectMapper,
                redisTemplateProvider == null ? null : redisTemplateProvider.getIfAvailable(),
                onlineRouteServiceProvider == null ? null : onlineRouteServiceProvider.getIfAvailable(),
                batchSize, claimLeaseMillis, maxAttempts, pollLockMillis, pollBuckets);
    }

    ControlEventDeliveryScheduler(
            ConversationControlEventRepository controlEventRepository,
            ControlNotificationDispatcher controlNotificationDispatcher,
            ObjectMapper objectMapper,
            StringRedisTemplate redisTemplate,
            OnlineRouteService onlineRouteService,
            int batchSize,
            long claimLeaseMillis,
            int maxAttempts,
            long pollLockMillis,
            int pollBuckets) {
        this.controlEventRepository = controlEventRepository;
        this.controlNotificationDispatcher = controlNotificationDispatcher;
        this.objectMapper = objectMapper;
        this.redisTemplate = redisTemplate;
        this.onlineRouteService = onlineRouteService;
        this.batchSize = Math.max(1, batchSize);
        this.claimLeaseMillis = Math.max(1_000L, claimLeaseMillis);
        this.maxAttempts = Math.max(1, maxAttempts);
        this.pollLockMillis = Math.max(1_000L, pollLockMillis);
        int shardCount = Math.max(1, controlEventRepository.cursorShardCount());
        this.bucketCount = this.redisTemplate == null
                ? 1
                : Math.min(shardCount, Math.max(1, pollBuckets));
        this.consecutiveEmptyPolls = new int[this.bucketCount];
        this.idleSkipsRemaining = new int[this.bucketCount];
        if (this.bucketCount > 1) {
            this.bucketExecutor = Executors.newFixedThreadPool(
                    Math.min(this.bucketCount, Math.max(2, Runtime.getRuntime().availableProcessors())),
                    new DaemonThreadFactory("control-event-poll-"));
        } else {
            this.bucketExecutor = null;
        }
    }

    public ControlEventDeliveryScheduler(
            ConversationControlEventRepository controlEventRepository,
            ControlNotificationDispatcher controlNotificationDispatcher,
            ObjectMapper objectMapper,
            int batchSize,
            long claimLeaseMillis,
            int maxAttempts) {
        this(controlEventRepository, controlNotificationDispatcher, objectMapper,
                (StringRedisTemplate) null, (OnlineRouteService) null,
                batchSize, claimLeaseMillis, maxAttempts, 5_000L, 1);
    }

    @PreDestroy
    public void shutdown() {
        if (bucketExecutor != null) {
            bucketExecutor.shutdownNow();
        }
    }

    @Scheduled(fixedDelayString = "${cheeseim.control-event.delivery.poll-interval-ms:1000}")
    public void deliverClaimableEvents() {
        if (bucketCount == 1) {
            pollBucket(0);
            return;
        }
        List<CompletableFuture<Void>> futures = new ArrayList<>(bucketCount);
        for (int bucket = 0; bucket < bucketCount; bucket++) {
            final int bucketIndex = bucket;
            futures.add(CompletableFuture.runAsync(() -> pollBucket(bucketIndex), bucketExecutor));
        }
        for (CompletableFuture<Void> future : futures) {
            future.join();
        }
    }

    private void pollBucket(int bucketIndex) {
        if (idleSkipsRemaining[bucketIndex] > 0) {
            idleSkipsRemaining[bucketIndex]--;
            return;
        }
        String lockKey = POLL_LOCK_KEY_PREFIX + bucketIndex;
        String lockOwner = tryAcquirePollLock(lockKey);
        if (redisTemplate != null && lockOwner == null) {
            return;
        }
        try {
            List<ConversationControlEvent> candidates = fetchCandidatesForBucket(bucketIndex);
            if (candidates == null || candidates.isEmpty()) {
                int skip = Math.min(MAX_IDLE_SKIP_TICKS, 1 << Math.min(consecutiveEmptyPolls[bucketIndex], 3));
                consecutiveEmptyPolls[bucketIndex] = Math.min(consecutiveEmptyPolls[bucketIndex] + 1, 4);
                idleSkipsRemaining[bucketIndex] = skip;
                return;
            }
            consecutiveEmptyPolls[bucketIndex] = 0;
            idleSkipsRemaining[bucketIndex] = 0;
            Set<String> seenEventIds = new HashSet<>();
            List<ConversationControlEvent> uniqueCandidates = new ArrayList<>(candidates.size());
            for (ConversationControlEvent candidate : candidates) {
                if (candidate == null || candidate.getEventId() == null
                        || !seenEventIds.add(candidate.getEventId())) {
                    continue;
                }
                uniqueCandidates.add(candidate);
            }
            List<ConversationControlEvent> claimedEvents;
            if (uniqueCandidates.size() == 1) {
                claimedEvents = controlEventRepository.claim(
                        uniqueCandidates.get(0).getEventId(), claimLeaseMillis)
                        .map(List::of)
                        .orElseGet(List::of);
            } else {
                claimedEvents = controlEventRepository.claimBatch(uniqueCandidates, claimLeaseMillis);
            }
            deliverClaimedEvents(claimedEvents);
        } finally {
            releasePollLock(lockKey, lockOwner);
        }
    }

    private List<ConversationControlEvent> fetchCandidatesForBucket(int bucketIndex) {
        if (bucketCount == 1) {
            return controlEventRepository.findClaimable(batchSize);
        }
        int totalShards = Math.max(1, controlEventRepository.cursorShardCount());
        int start = (totalShards * bucketIndex) / bucketCount;
        int end = (totalShards * (bucketIndex + 1)) / bucketCount;
        return controlEventRepository.findClaimableInShardRange(start, end, batchSize);
    }

    private String tryAcquirePollLock(String lockKey) {
        if (redisTemplate == null) {
            return null;
        }
        String owner = UUID.randomUUID().toString();
        try {
            Boolean acquired = redisTemplate.opsForValue()
                    .setIfAbsent(lockKey, owner, Duration.ofMillis(pollLockMillis));
            return Boolean.TRUE.equals(acquired) ? owner : null;
        } catch (RuntimeException exception) {
            log.debug("event=control_event_poll_lease_acquire_failed lockKey={}",
                    lockKey, SafeLogSanitizer.sanitizeThrowable(exception));
            return null;
        }
    }

    private void releasePollLock(String lockKey, String owner) {
        if (redisTemplate == null || owner == null) {
            return;
        }
        try {
            redisTemplate.execute(RELEASE_LOCK_SCRIPT, List.of(lockKey), owner);
        } catch (RuntimeException exception) {
            log.debug("event=control_event_poll_lease_release_failed lockKey={}",
                    lockKey, SafeLogSanitizer.sanitizeThrowable(exception));
        }
    }

    private void deliverClaimedEvents(List<ConversationControlEvent> claimedEvents) {
        if (claimedEvents == null || claimedEvents.isEmpty()) {
            return;
        }
        Map<String, List<RouteSnapshot>> routesByUser = resolveOnlineRoutes(claimedEvents);

        List<PreparedEvent> preparedEvents = new ArrayList<>(claimedEvents.size());
        List<ControlNotificationReq> allRequests = new ArrayList<>(claimedEvents.size());
        List<ConversationControlEvent> toMarkDelivered = new ArrayList<>(claimedEvents.size());
        for (ConversationControlEvent event : claimedEvents) {
            List<String> targetUserIds = event.getTargetUserIds();
            if (targetUserIds == null || targetUserIds.isEmpty()) {
                toMarkDelivered.add(event);
                continue;
            }
            List<String> effectiveTargets;
            if (routesByUser != null) {
                effectiveTargets = new ArrayList<>(targetUserIds.size());
                for (String targetUserId : targetUserIds) {
                    if (targetUserId == null || targetUserId.isBlank()) {
                        continue;
                    }
                    List<RouteSnapshot> routes = routesByUser.get(targetUserId);
                    if (routes != null && !routes.isEmpty()) {
                        effectiveTargets.add(targetUserId);
                    }
                }
                // 目标全部确认离线时直接收敛为 DELIVERED，避免 3 轮 90s 无效重试；离线端上线后经控制事件游标补齐。
                if (effectiveTargets.isEmpty()) {
                    toMarkDelivered.add(event);
                    continue;
                }
            } else {
                effectiveTargets = targetUserIds;
            }
            try {
                ServerEnvelope envelope = toEnvelope(event);
                int startIndex = allRequests.size();
                for (String targetUserId : effectiveTargets) {
                    if (targetUserId == null || targetUserId.isBlank()) {
                        continue;
                    }
                    ControlNotificationReq request = new ControlNotificationReq();
                    request.setUserId(targetUserId);
                    // 首次直推与 outbox 补偿必须复用同一个幂等键；连接侧的去重键会再包含目标用户/设备，
                    // 因此同一控制事件投递给多个目标不会互相抑制。
                    request.setDeliveryId(event.getEventId());
                    request.setEnvelope(envelope);
                    allRequests.add(request);
                }
                preparedEvents.add(new PreparedEvent(event, startIndex, allRequests.size()));
            } catch (Exception exception) {
                if (event.getDeliveryAttempt() >= maxAttempts) {
                    // 毒丸事件达到最大尝试次数后强制收敛，防止永久卡死分片头部。
                    toMarkDelivered.add(event);
                }
                log.warn("event=control_event_delivery_retry_scheduled eventId={} attempt={}",
                        event.getEventId(), event.getDeliveryAttempt(),
                        SafeLogSanitizer.sanitizeThrowable(exception));
            }
        }

        if (preparedEvents.isEmpty()) {
            flushDeliveredMarks(toMarkDelivered);
            return;
        }

        List<Boolean> batchResults = null;
        if (allRequests.size() > 1) {
            try {
                List<Boolean> results = (routesByUser != null
                        && controlNotificationDispatcher instanceof ControlNotificationDispatcherImpl impl)
                        ? impl.dispatchBatchWithPreloadedRoutes(allRequests, routesByUser)
                        : controlNotificationDispatcher.dispatchBatch(allRequests);
                if (results != null && results.size() == allRequests.size()) {
                    batchResults = results;
                }
            } catch (RuntimeException exception) {
                for (PreparedEvent prepared : preparedEvents) {
                    if (prepared.event().getDeliveryAttempt() >= maxAttempts) {
                        toMarkDelivered.add(prepared.event());
                    }
                }
                flushDeliveredMarks(toMarkDelivered);
                log.warn("event=control_event_batch_delivery_retry_scheduled count={}",
                        allRequests.size(), SafeLogSanitizer.sanitizeThrowable(exception));
                return;
            }
        }

        for (PreparedEvent prepared : preparedEvents) {
            ConversationControlEvent event = prepared.event();
            try {
                boolean allAccepted = true;
                for (int idx = prepared.startIndex(); idx < prepared.endIndex(); idx++) {
                    if (batchResults != null) {
                        allAccepted &= Boolean.TRUE.equals(batchResults.get(idx));
                    } else {
                        allAccepted &= controlNotificationDispatcher.dispatch(allRequests.get(idx));
                    }
                }
                if (allAccepted || event.getDeliveryAttempt() >= maxAttempts) {
                    toMarkDelivered.add(event);
                }
            } catch (Exception exception) {
                if (event.getDeliveryAttempt() >= maxAttempts) {
                    toMarkDelivered.add(event);
                }
                log.warn("event=control_event_delivery_retry_scheduled eventId={}",
                        event.getEventId(), SafeLogSanitizer.sanitizeThrowable(exception));
            }
        }
        flushDeliveredMarks(toMarkDelivered);
    }

    private void flushDeliveredMarks(List<ConversationControlEvent> events) {
        if (events == null || events.isEmpty()) {
            return;
        }
        if (events.size() == 1) {
            ConversationControlEvent single = events.get(0);
            markDeliveredSafely(single, true);
            return;
        }
        long marked = controlEventRepository.markDeliveredBatch(events);
        log.debug("event=control_event_delivered_marked requested={} marked={}", events.size(), marked);
    }

    private Map<String, List<RouteSnapshot>> resolveOnlineRoutes(List<ConversationControlEvent> claimedEvents) {
        if (onlineRouteService == null) {
            return null;
        }
        Set<String> allUserIds = new LinkedHashSet<>();
        for (ConversationControlEvent event : claimedEvents) {
            if (event.getTargetUserIds() == null) {
                continue;
            }
            for (String userId : event.getTargetUserIds()) {
                if (userId != null && !userId.isBlank()) {
                    allUserIds.add(userId);
                }
            }
        }
        if (allUserIds.isEmpty()) {
            return Map.of();
        }
        try {
            return onlineRouteService.findByUsers(allUserIds);
        } catch (RuntimeException exception) {
            log.debug("event=control_event_route_lookup_failed userCount={}",
                    allUserIds.size(), SafeLogSanitizer.sanitizeThrowable(exception));
            return null;
        }
    }

    private void markDeliveredSafely(ConversationControlEvent event, boolean onlineAccepted) {
        if (controlEventRepository.markDelivered(event.getEventId(), event.getClaimToken())) {
            log.debug("event=control_event_delivery_completed eventId={} cursor={} onlineAccepted={}",
                    event.getEventId(), event.getCursor(), onlineAccepted);
        }
    }

    private record PreparedEvent(ConversationControlEvent event, int startIndex, int endIndex) {
    }

    private ServerEnvelope toEnvelope(ConversationControlEvent event) throws Exception {
        return switch (event.getType()) {
            case MESSAGE_SEND_REJECTED -> MessageSendRejectedProtocol.toEnvelope(event, objectMapper);
            case READ_ADVANCED -> toMapEnvelope(CommandType.CHAT_READ, event);
            case MESSAGE_REVOKED -> toMapEnvelope(CommandType.CHAT_REVOKE, event);
            // payload 固定为 conversationId/senderId/action/expiresAt，ProtoEnvelopeMapper 会编码为
            // ProtoChatTypingNotify；START 与 STOP 均由 action 与 expiresAt 表达。
            case TYPING_STARTED, TYPING_STOPPED -> toMapEnvelope(CommandType.CHAT_TYPING, event);
            case DELIVERY_ADVANCED -> toMapEnvelope(CommandType.CHAT_DELIVERY, event);
        };
    }

    private ServerEnvelope toMapEnvelope(CommandType command, ConversationControlEvent event) throws Exception {
        Map<String, Object> payload = event.getPayload() == null || event.getPayload().isBlank()
                ? Map.of()
                : objectMapper.readValue(event.getPayload(), new TypeReference<>() { });
        return ServerEnvelope.of(command, event.getEventId(), payload);
    }
}
