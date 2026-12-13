package com.cheeseocean.im.postman.task;

import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.rpc.ControlNotificationDispatcher;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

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
            @Value("${cheeseim.control-event.delivery.batch-size:100}") int batchSize,
            @Value("${cheeseim.control-event.delivery.claim-lease-ms:30000}") long claimLeaseMillis,
            @Value("${cheeseim.control-event.delivery.max-attempts:3}") int maxAttempts,
            @Value("${cheeseim.control-event.delivery.poll-lock-ms:5000}") long pollLockMillis,
            @Value("${cheeseim.control-event.delivery.poll-buckets:8}") int pollBuckets) {
        this.controlEventRepository = controlEventRepository;
        this.controlNotificationDispatcher = controlNotificationDispatcher;
        this.objectMapper = objectMapper;
        this.redisTemplate = redisTemplateProvider == null ? null : redisTemplateProvider.getIfAvailable();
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
            AtomicInteger idx = new AtomicInteger();
            this.bucketExecutor = Executors.newFixedThreadPool(
                    Math.min(this.bucketCount, Math.max(2, Runtime.getRuntime().availableProcessors())),
                    runnable -> {
                        Thread thread = new Thread(runnable, "control-event-poll-" + idx.incrementAndGet());
                        thread.setDaemon(true);
                        return thread;
                    });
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
        this(controlEventRepository, controlNotificationDispatcher, objectMapper, null,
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
            Set<String> claimedEventIds = new HashSet<>();
            for (ConversationControlEvent candidate : candidates) {
                if (candidate == null || candidate.getEventId() == null
                        || !claimedEventIds.add(candidate.getEventId())) {
                    continue;
                }
                controlEventRepository.claim(candidate.getEventId(), claimLeaseMillis)
                        .ifPresent(this::deliverClaimedEvent);
            }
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
            log.debug("获取控制事件轮询租约失败，本轮跳过扫描，lockKey={}", lockKey, exception);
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
            log.debug("释放控制事件轮询租约失败，将随 TTL 自动过期，lockKey={}", lockKey, exception);
        }
    }

    private void deliverClaimedEvent(ConversationControlEvent event) {
        try {
            ServerEnvelope envelope = toEnvelope(event);
            List<String> targetUserIds = event.getTargetUserIds();
            List<ControlNotificationReq> requests = new ArrayList<>(targetUserIds.size());
            for (String targetUserId : targetUserIds) {
                ControlNotificationReq request = new ControlNotificationReq();
                request.setUserId(targetUserId);
                // 首次直推与 outbox 补偿必须复用同一个幂等键；连接侧的去重键会再包含目标用户/设备，
                // 因此同一控制事件投递给多个目标不会互相抑制。
                request.setDeliveryId(event.getEventId());
                request.setEnvelope(envelope);
                requests.add(request);
            }
            boolean allAccepted = true;
            if (requests.size() > 1) {
                List<Boolean> batchResults = controlNotificationDispatcher.dispatchBatch(requests);
                if (batchResults != null && batchResults.size() == requests.size()) {
                    for (Boolean accepted : batchResults) {
                        allAccepted &= Boolean.TRUE.equals(accepted);
                    }
                } else {
                    for (ControlNotificationReq request : requests) {
                        allAccepted &= controlNotificationDispatcher.dispatch(request);
                    }
                }
            } else if (requests.size() == 1) {
                allAccepted = controlNotificationDispatcher.dispatch(requests.get(0));
            }
            if ((allAccepted || event.getDeliveryAttempt() >= maxAttempts)
                    && controlEventRepository.markDelivered(event.getEventId(), event.getClaimToken())) {
                log.debug("控制事件结束在线投递: eventId={}, cursor={}, onlineAccepted={}",
                        event.getEventId(), event.getCursor(), allAccepted);
            }
        } catch (Exception exception) {
            log.warn("控制事件投递失败，将在租约到期后重试: eventId={}", event.getEventId(), exception);
        }
    }

    private ServerEnvelope toEnvelope(ConversationControlEvent event) throws Exception {
        CommandType command = switch (event.getType()) {
            case READ_ADVANCED -> CommandType.CHAT_READ;
            case MESSAGE_REVOKED -> CommandType.CHAT_REVOKE;
            // payload 固定为 conversationId/senderId/action/expiresAt，ProtoEnvelopeMapper 会编码为
            // ProtoChatTypingNotify；START 与 STOP 均由 action 与 expiresAt 表达。
            case TYPING_STARTED, TYPING_STOPPED -> CommandType.CHAT_TYPING;
            case DELIVERY_ADVANCED -> CommandType.CHAT_DELIVERY;
        };
        Map<String, Object> payload = event.getPayload() == null || event.getPayload().isBlank()
                ? Map.of()
                : objectMapper.readValue(event.getPayload(), new TypeReference<>() { });
        return ServerEnvelope.of(command, event.getEventId(), payload);
    }
}
