package com.cheeseocean.im.postmaster.delivery;

import com.cheeseocean.im.common.api.dispatch.OnlineDispatcher;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageResp;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchPayload;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchResult;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.OfflinePushTriggerReason;
import com.cheeseocean.im.common.api.event.OfflinePushEvent;
import com.cheeseocean.im.common.api.route.OnlineRouteQueryService;
import com.cheeseocean.im.common.core.gateway.AsyncGatewayPushTransport;
import com.cheeseocean.im.common.core.gateway.GatewayPushFailureReason;
import com.cheeseocean.im.common.core.gateway.GatewayPushResult;
import com.cheeseocean.im.common.core.gateway.GatewayPushTransport;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.node.DrainParticipant;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import com.cheeseocean.im.common.core.push.OfflinePushEventFactory;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import com.cheeseocean.im.postmaster.sender.OfflinePushEventProducer;
import jakarta.annotation.PreDestroy;
import org.apache.dubbo.config.annotation.DubboReference;
import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * 在线直推投递器。
 *
 * <p>在历史提交与普通群扇出后，按微批聚合路由查询并在多路复用直连通道上并发管道化投递至目标
 * {@code postoffice} 节点；离线或全节点未达时按 {@code needOfflinePush} 门控批量触发
 * {@code OFFLINE_PUSH} 交由 {@code postman} 处理。</p>
 *
 * @author xxxcrel
 */
@Component
public class OnlineDeliveryDispatcher implements DrainParticipant {

    private static final Logger log = CommonLoggers.POSTMASTER;
    private static final int GROUP_BATCH_FLUSH_WINDOW = 1_000;
    private static final long SATURATED_WARN_INTERVAL_MS = 1_000L;
    private static final Message DRAIN_WAKEUP_SENTINEL = new Message();

    @DubboReference(check = false)
    private OnlineRouteQueryService onlineRouteQueryService;

    @DubboReference(check = false, retries = 0)
    private OnlineDispatcher onlineDispatcher;

    private final OnlineRouteService onlineRouteService;
    private final OfflinePushEventProducer offlinePushProducer;
    private final GatewayPushTransport gatewayPushTransport;
    private final OfflinePushEventFactory offlinePushEventFactory;
    private final ExecutorService[] deliveryShards;
    private final ShardWorker[] shardWorkers;
    private final long totalQueueCapacity;
    private final AtomicLong nextSaturatedWarnAtMs = new AtomicLong(0L);
    private final AtomicLong suppressedSaturatedWarns = new AtomicLong(0L);
    private final AtomicLong suppressedSaturatedMessages = new AtomicLong(0L);
    private volatile boolean accepting = true;

    @Autowired
    public OnlineDeliveryDispatcher(
            ObjectProvider<OnlineRouteService> onlineRouteServiceProvider,
            OfflinePushEventProducer offlinePushProducer,
            ObjectProvider<GatewayPushTransport> gatewayPushTransportProvider,
            OfflinePushEventFactory offlinePushEventFactory,
            @Value("${cheeseim.postmaster.online-delivery.shards:16}") int shards,
            @Value("${cheeseim.postmaster.online-delivery.queue-capacity:4096}") int queueCapacity,
            @Value("${cheeseim.postmaster.online-delivery.max-batch-size:256}") int maxBatchSize) {
        this(
                null,
                onlineRouteServiceProvider,
                null,
                offlinePushProducer,
                gatewayPushTransportProvider,
                offlinePushEventFactory,
                shards,
                queueCapacity,
                maxBatchSize);
    }

    OnlineDeliveryDispatcher(
            OnlineRouteQueryService onlineRouteQueryService,
            ObjectProvider<OnlineRouteService> onlineRouteServiceProvider,
            OnlineDispatcher onlineDispatcher,
            OfflinePushEventProducer offlinePushProducer,
            ObjectProvider<GatewayPushTransport> gatewayPushTransportProvider,
            OfflinePushEventFactory offlinePushEventFactory,
            int shards,
            int queueCapacity,
            int maxBatchSize) {
        this.onlineRouteQueryService = onlineRouteQueryService;
        this.onlineRouteService = onlineRouteServiceProvider == null ? null : onlineRouteServiceProvider.getIfAvailable();
        this.onlineDispatcher = onlineDispatcher;
        this.offlinePushProducer = offlinePushProducer;
        this.gatewayPushTransport = gatewayPushTransportProvider == null ? null : gatewayPushTransportProvider.getIfAvailable();
        this.offlinePushEventFactory = offlinePushEventFactory;
        this.deliveryShards = null;
        int safeShards = Math.max(1, shards);
        int safeQueue = Math.max(1, queueCapacity);
        int safeMaxBatch = Math.max(1, maxBatchSize);
        this.totalQueueCapacity = (long) safeShards * safeQueue;
        this.shardWorkers = new ShardWorker[safeShards];
        for (int i = 0; i < safeShards; i++) {
            this.shardWorkers[i] = new ShardWorker(i, safeQueue, safeMaxBatch);
        }
        for (ShardWorker worker : this.shardWorkers) {
            worker.start();
        }
        ImMetrics.registerOnlineDeliveryQueueGauges(this::totalQueuedMessages, () -> this.totalQueueCapacity);
    }

    OnlineDeliveryDispatcher(
            OnlineRouteQueryService onlineRouteQueryService,
            ObjectProvider<OnlineRouteService> onlineRouteServiceProvider,
            OnlineDispatcher onlineDispatcher,
            OfflinePushEventProducer offlinePushProducer,
            ObjectProvider<GatewayPushTransport> gatewayPushTransportProvider,
            OfflinePushEventFactory offlinePushEventFactory) {
        this(onlineRouteQueryService, onlineRouteServiceProvider, onlineDispatcher,
                offlinePushProducer, gatewayPushTransportProvider, offlinePushEventFactory, (ExecutorService[]) null);
    }

    OnlineDeliveryDispatcher(
            OnlineRouteQueryService onlineRouteQueryService,
            ObjectProvider<OnlineRouteService> onlineRouteServiceProvider,
            OnlineDispatcher onlineDispatcher,
            OfflinePushEventProducer offlinePushProducer,
            ObjectProvider<GatewayPushTransport> gatewayPushTransportProvider,
            OfflinePushEventFactory offlinePushEventFactory,
            ExecutorService onlineDeliveryExecutor) {
        this(onlineRouteQueryService, onlineRouteServiceProvider, onlineDispatcher,
                offlinePushProducer, gatewayPushTransportProvider, offlinePushEventFactory,
                onlineDeliveryExecutor == null ? null : new ExecutorService[]{onlineDeliveryExecutor});
    }

    OnlineDeliveryDispatcher(
            OnlineRouteQueryService onlineRouteQueryService,
            ObjectProvider<OnlineRouteService> onlineRouteServiceProvider,
            OnlineDispatcher onlineDispatcher,
            OfflinePushEventProducer offlinePushProducer,
            ObjectProvider<GatewayPushTransport> gatewayPushTransportProvider,
            OfflinePushEventFactory offlinePushEventFactory,
            ExecutorService[] deliveryShards) {
        this.onlineRouteQueryService = onlineRouteQueryService;
        this.onlineRouteService = onlineRouteServiceProvider == null ? null : onlineRouteServiceProvider.getIfAvailable();
        this.onlineDispatcher = onlineDispatcher;
        this.offlinePushProducer = offlinePushProducer;
        this.gatewayPushTransport = gatewayPushTransportProvider == null ? null : gatewayPushTransportProvider.getIfAvailable();
        this.offlinePushEventFactory = offlinePushEventFactory;
        this.deliveryShards = deliveryShards;
        this.shardWorkers = null;
        this.totalQueueCapacity = 0L;
    }

    long totalQueuedMessages() {
        if (shardWorkers == null) {
            return 0L;
        }
        long total = 0L;
        for (ShardWorker worker : shardWorkers) {
            total += worker.queuedCount();
        }
        return total;
    }

    long totalQueueCapacity() {
        return totalQueueCapacity;
    }

    boolean isAccepting() {
        return accepting;
    }

    long suppressedSaturatedWarnCount() {
        return suppressedSaturatedWarns.get();
    }

    @Override
    public String name() {
        return "online-delivery-dispatcher";
    }

    @Override
    public int order() {
        return 120;
    }

    @Override
    public void awaitFlush(Duration timeout) {
        long timeoutMs = timeout == null ? 5_000L : Math.max(100L, timeout.toMillis());
        shutdownWithTimeout(timeoutMs);
    }

    @PreDestroy
    public void shutdown() {
        shutdownWithTimeout(5_000L);
    }

    private void shutdownWithTimeout(long timeoutMs) {
        if (shardWorkers != null) {
            shutdownShardWorkers(timeoutMs);
            return;
        }
        if (deliveryShards == null || deliveryShards.length == 0) {
            return;
        }
        shutdownLegacyShards(timeoutMs);
    }

    private void shutdownShardWorkers(long timeoutMs) {
        accepting = false;
        for (ShardWorker worker : shardWorkers) {
            worker.beginDrain();
        }
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        boolean timedOut = false;
        for (ShardWorker worker : shardWorkers) {
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                if (worker.isAlive()) {
                    timedOut = true;
                }
                continue;
            }
            if (!worker.awaitTermination(remainingNanos)) {
                timedOut = true;
            }
        }
        List<Message> undrained = new ArrayList<>();
        for (ShardWorker worker : shardWorkers) {
            if (worker.isAlive()) {
                worker.forceInterrupt();
            }
            int drainedCount = worker.drainRemaining(undrained);
            if (drainedCount > 0) {
                log.warn("event=delivery_shard_shutdown_undrained shard={} count={}",
                        worker.shardIndex(), drainedCount);
            }
        }
        if (!undrained.isEmpty()) {
            handleQueueSaturated(undrained, "shutdown_undrained", null);
        } else if (timedOut) {
            log.warn("event=delivery_shard_shutdown_timeout_inflight timeoutMs={}", timeoutMs);
        }
    }

    private void shutdownLegacyShards(long timeoutMs) {
        for (ExecutorService shard : deliveryShards) {
            if (shard != null) {
                shard.shutdown();
            }
        }
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        int totalUndrained = 0;
        for (int i = 0; i < deliveryShards.length; i++) {
            ExecutorService shard = deliveryShards[i];
            if (shard == null) {
                continue;
            }
            long remainingNanos = Math.max(0L, deadlineNanos - System.nanoTime());
            try {
                if (!shard.awaitTermination(remainingNanos, TimeUnit.NANOSECONDS)) {
                    List<Runnable> undrained = shard.shutdownNow();
                    if (!undrained.isEmpty()) {
                        totalUndrained += undrained.size();
                        log.warn("event=delivery_shard_shutdown_undrained shard={} count={}", i, undrained.size());
                    }
                }
            } catch (InterruptedException interrupted) {
                List<Runnable> undrained = shard.shutdownNow();
                if (!undrained.isEmpty()) {
                    totalUndrained += undrained.size();
                    log.warn("event=delivery_shard_shutdown_undrained shard={} count={}", i, undrained.size());
                }
                Thread.currentThread().interrupt();
            }
        }
        if (totalUndrained > 0) {
            ImMetrics.deliveryRetry("shutdown_undrained", "dropped");
        }
    }

    /**
     * 非阻塞投递入口：按 {@code conversationId} 分片投往有界分片队列，由单线程微批排空 Worker
     * 自动合批执行，保证同会话严格 FIFO 保序、跨会话全并发，且绝不向 {@code INGRESS} 写库线程抛出异常。
     * 队列满载或停机期间将本批溢出消息汇总后统一按 {@code needOfflinePush} 门控转离线兜底；
     * 未装配异步分片（单测模式）时同步安全执行。
     */
    public void deliverBatchAsync(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        if (shardWorkers != null) {
            deliverToShardWorkers(messages);
            return;
        }
        if (deliveryShards == null || deliveryShards.length == 0) {
            executeAsyncSafely(new ArrayList<>(messages));
            return;
        }
        deliverToLegacyShards(messages);
    }

    private void deliverToShardWorkers(List<Message> messages) {
        if (!accepting) {
            List<Message> nonNull = collectNonNull(messages);
            if (!nonNull.isEmpty()) {
                handleQueueSaturated(nonNull, "shutdown_undrained", null);
            }
            return;
        }
        int shardCount = shardWorkers.length;
        List<Message> overflowed = null;
        for (Message message : messages) {
            if (message == null) {
                continue;
            }
            int shardIndex = shardCount == 1
                    ? 0
                    : Math.floorMod(resolveShardKey(message).hashCode(), shardCount);
            ShardWorker worker = shardWorkers[shardIndex];
            if (!worker.offer(message)) {
                if (overflowed == null) {
                    overflowed = new ArrayList<>();
                }
                overflowed.add(message);
            } else if (!accepting && worker.remove(message)) {
                if (overflowed == null) {
                    overflowed = new ArrayList<>();
                }
                overflowed.add(message);
            }
        }
        if (overflowed != null && !overflowed.isEmpty()) {
            handleQueueSaturated(overflowed, "queue_saturated", null);
        }
    }

    private void deliverToLegacyShards(List<Message> messages) {
        if (deliveryShards.length == 1) {
            List<Message> snapshot = collectNonNull(messages);
            if (snapshot.isEmpty()) {
                return;
            }
            ExecutorService shard = deliveryShards[0];
            if (shard == null) {
                executeAsyncSafely(snapshot);
                return;
            }
            try {
                shard.execute(() -> executeAsyncSafely(snapshot));
            } catch (RejectedExecutionException rejected) {
                handleQueueSaturated(snapshot, "queue_saturated", rejected);
            }
            return;
        }
        Map<String, List<Message>> byConversation = new LinkedHashMap<>();
        for (Message message : messages) {
            if (message == null) {
                continue;
            }
            String shardKey = resolveShardKey(message);
            byConversation.computeIfAbsent(shardKey, ignored -> new ArrayList<>()).add(message);
        }
        List<Message> overflowed = null;
        RejectedExecutionException firstRejected = null;
        for (Map.Entry<String, List<Message>> entry : byConversation.entrySet()) {
            int shardIndex = Math.floorMod(entry.getKey().hashCode(), deliveryShards.length);
            ExecutorService shard = deliveryShards[shardIndex];
            List<Message> convBatch = entry.getValue();
            if (shard == null) {
                executeAsyncSafely(convBatch);
                continue;
            }
            try {
                shard.execute(() -> executeAsyncSafely(convBatch));
            } catch (RejectedExecutionException rejected) {
                if (overflowed == null) {
                    overflowed = new ArrayList<>();
                    firstRejected = rejected;
                }
                overflowed.addAll(convBatch);
            }
        }
        if (overflowed != null && !overflowed.isEmpty()) {
            handleQueueSaturated(overflowed, "queue_saturated", firstRejected);
        }
    }

    private static List<Message> collectNonNull(List<Message> messages) {
        List<Message> nonNull = new ArrayList<>(messages.size());
        for (Message message : messages) {
            if (message != null) {
                nonNull.add(message);
            }
        }
        return nonNull;
    }

    private static String resolveShardKey(Message message) {
        if (message.getConversationId() != null && !message.getConversationId().isBlank()) {
            return message.getConversationId();
        }
        if (message.getReceiverId() != null && !message.getReceiverId().isBlank()) {
            return message.getReceiverId();
        }
        return "";
    }

    private void executeAsyncSafely(List<Message> messages) {
        try {
            handleBatch(messages);
        } catch (RuntimeException exception) {
            ImMetrics.deliveryRetry("async_dispatch_failed", "dropped");
            log.warn("event=delivery_async_batch_failed batchSize={}",
                    messages.size(), SafeLogSanitizer.sanitizeThrowable(exception));
        }
    }

    private void handleQueueSaturated(List<Message> messages, String metricReason, Throwable cause) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        ImMetrics.deliveryRetry(metricReason, "offline_fallback");
        List<KeyedMessage<OfflinePushEvent>> offlineEvents = new ArrayList<>();
        int droppedWithoutOfflinePush = 0;
        for (Message message : messages) {
            if (message == null) {
                continue;
            }
            boolean collectedAny = false;
            for (String target : resolveTargets(message)) {
                if (needsOfflinePush(message)) {
                    offlineEvents.add(new KeyedMessage<>(
                            target,
                            offlinePushEventFactory.create(
                                    target, message, OfflinePushTriggerReason.DELIVERY_QUEUE_SATURATED)));
                    collectedAny = true;
                }
            }
            if (!collectedAny) {
                droppedWithoutOfflinePush++;
            }
        }
        logQueueSaturatedSummary(metricReason, messages.size(), offlineEvents.size(), droppedWithoutOfflinePush, cause);
        if (droppedWithoutOfflinePush > 0) {
            ImMetrics.deliveryRetry(metricReason, "dropped");
        }
        try {
            emitOfflineEvents(offlineEvents);
        } catch (RuntimeException exception) {
            ImMetrics.deliveryRetry(metricReason + "_offline_failed", "dropped");
            log.warn("event=delivery_queue_saturated_offline_fallback_failed reason={} batchSize={}",
                    metricReason, offlineEvents.size(), SafeLogSanitizer.sanitizeThrowable(exception));
        }
    }

    private void logQueueSaturatedSummary(
            String reason,
            int batchSize,
            int offlineFallbackCount,
            int droppedWithoutOfflinePush,
            Throwable cause) {
        long nowMs = System.currentTimeMillis();
        long allowedAt = nextSaturatedWarnAtMs.get();
        if (nowMs >= allowedAt && nextSaturatedWarnAtMs.compareAndSet(allowedAt, nowMs + SATURATED_WARN_INTERVAL_MS)) {
            long suppressedCalls = suppressedSaturatedWarns.getAndSet(0L);
            long suppressedMsgs = suppressedSaturatedMessages.getAndSet(0L);
            if (cause != null) {
                log.warn(
                        "event=delivery_async_queue_saturated reason={} batchSize={} offlineFallbackCount={} droppedCount={} suppressedCalls={} suppressedMessages={} totalQueued={}",
                        reason, batchSize, offlineFallbackCount, droppedWithoutOfflinePush,
                        suppressedCalls, suppressedMsgs, totalQueuedMessages(),
                        SafeLogSanitizer.sanitizeThrowable(cause));
            } else {
                log.warn(
                        "event=delivery_async_queue_saturated reason={} batchSize={} offlineFallbackCount={} droppedCount={} suppressedCalls={} suppressedMessages={} totalQueued={}",
                        reason, batchSize, offlineFallbackCount, droppedWithoutOfflinePush,
                        suppressedCalls, suppressedMsgs, totalQueuedMessages());
            }
        } else {
            suppressedSaturatedWarns.incrementAndGet();
            suppressedSaturatedMessages.addAndGet(batchSize);
        }
    }

    /**
     * 普通群写扩散批投递：对 {@code memberIds} 去重后仅查询 1 次 Redis 在线路由，
     * 并将同一份路由快照复用于 {@code templates × uniqueMembers} 全批消息。
     */
    public void deliverGroupBatch(List<Message> templates, List<String> memberIds) {
        if (templates == null || templates.isEmpty() || memberIds == null || memberIds.isEmpty()) {
            return;
        }
        List<Message> validTemplates = new ArrayList<>(templates.size());
        long deliveryNowMs = System.currentTimeMillis();
        for (Message template : templates) {
            if (template == null) {
                continue;
            }
            long originTs = template.getCreateTime() != null && template.getCreateTime() > 0L
                    ? template.getCreateTime()
                    : template.getGatewayRecvAtMs();
            if (originTs > 0L) {
                ImMetrics.messageStageDeltaMs(OpsConstants.STAGE_DELIVERY_QUEUE_WAIT, deliveryNowMs - originTs);
            }
            validTemplates.add(template);
        }
        if (validTemplates.isEmpty()) {
            return;
        }
        Set<String> uniqueMembers = new LinkedHashSet<>(memberIds.size());
        for (String memberId : memberIds) {
            if (memberId != null && !memberId.isBlank()) {
                uniqueMembers.add(memberId);
            }
        }
        if (uniqueMembers.isEmpty()) {
            return;
        }

        long routePushStart = ImMetrics.startTimer();
        // 整批成员仅查 1 次在线路由并预分组，严禁在分窗合帧时重复查询 Redis。
        Map<String, List<RouteSnapshot>> routesByUser = findUsersRoutes(uniqueMembers, Set.of());
        Map<String, List<MemberNodeTarget>> nodeTargetsByMember = new LinkedHashMap<>(uniqueMembers.size());
        for (String memberId : uniqueMembers) {
            List<RouteSnapshot> routes = routesByUser.getOrDefault(memberId, List.of());
            if (routes == null || routes.isEmpty()) {
                continue;
            }
            Map<String, List<RouteSnapshot>> routesByNode = groupRoutesByNode(routes);
            List<MemberNodeTarget> targets = new ArrayList<>(routesByNode.size());
            for (Map.Entry<String, List<RouteSnapshot>> entry : routesByNode.entrySet()) {
                List<String> connectionIds = entry.getValue().stream()
                        .map(RouteSnapshot::getConnectionId)
                        .filter(connectionId -> connectionId != null && !connectionId.isBlank())
                        .distinct()
                        .toList();
                targets.add(new MemberNodeTarget(entry.getKey(), connectionIds));
            }
            nodeTargetsByMember.put(memberId, targets);
        }

        boolean batchTransportCapable = gatewayPushTransport instanceof AsyncGatewayPushTransport asyncTransport
                && gatewayPushTransport.isAvailable()
                && asyncTransport.supportsBatchDelivery();
        List<PendingReceiverDelivery> receiverDeliveries = new ArrayList<>(validTemplates.size() * uniqueMembers.size());
        List<KeyedMessage<OfflinePushEvent>> offlineEvents = new ArrayList<>();
        Map<String, List<PendingNodeRequest>> batchedNodeRequests = new LinkedHashMap<>();

        for (Message template : validTemplates) {
            for (String memberId : uniqueMembers) {
                List<MemberNodeTarget> nodeTargets = nodeTargetsByMember.get(memberId);
                if (nodeTargets == null || nodeTargets.isEmpty()) {
                    if (!memberId.equals(template.getSenderId())) {
                        collectOfflinePushIfNeeded(
                                offlineEvents, memberId, template, OfflinePushTriggerReason.ROUTE_ABSENT);
                    }
                    continue;
                }
                Message memberMessage = copyWithReceiver(template, memberId);
                List<CompletableFuture<NodeDispatchOutcome>> nodeFutures = new ArrayList<>(nodeTargets.size());
                for (MemberNodeTarget target : nodeTargets) {
                    DispatchMessageReq req = buildDispatchReqForConnections(memberId, target.connectionIds(), memberMessage);
                    String gatewayNode = target.gatewayNode();
                    nodeFutures.add(enqueueOrDispatch(gatewayNode, req, batchTransportCapable, batchedNodeRequests));
                    if (batchTransportCapable && !gatewayNode.isEmpty()) {
                        List<PendingNodeRequest> pending = batchedNodeRequests.get(gatewayNode);
                        if (pending != null && pending.size() >= GROUP_BATCH_FLUSH_WINDOW) {
                            batchedNodeRequests.remove(gatewayNode);
                            flushNodeBatch((AsyncGatewayPushTransport) gatewayPushTransport, gatewayNode, pending);
                        }
                    }
                }
                receiverDeliveries.add(new PendingReceiverDelivery(memberId, memberMessage, nodeFutures));
            }
        }
        flushBatchedNodeRequests(batchedNodeRequests);
        collectReceiverOutcomes(receiverDeliveries, offlineEvents);
        ImMetrics.messageStageLatency(OpsConstants.STAGE_ROUTE_AND_DIRECT_PUSH, System.nanoTime() - routePushStart);
        emitOfflineEvents(offlineEvents);
    }

    public void deliverBatch(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        try {
            handleBatch(messages);
        } catch (RuntimeException exception) {
            log.error("event=delivery_batch_failed batchSize={}",
                    messages.size(), SafeLogSanitizer.sanitizeThrowable(exception));
            throw exception;
        }
    }

    public void deliver(Message message) {
        try {
            handle(message);
        } catch (RuntimeException exception) {
            log.error("event=delivery_event_failed serverMsgId={} receiverId={}",
                    message == null ? null : message.getServerMsgId(),
                    message == null ? null : message.getReceiverId(),
                    SafeLogSanitizer.sanitizeThrowable(exception));
            throw exception;
        }
    }

    void handle(Message message) {
        if (message == null) {
            return;
        }
        handleBatch(List.of(message));
    }

    /**
     * 按五个阶段执行批次投递：目标收集 → 批量查路由与节点合帧派发 → 接收方结果汇总
     * （含部分节点缺口留痕、全节点未达转离线资格判定）
     * → 发送者多端异步同步 → 离线事件批推。
     */
    void handleBatch(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        long routePushStart = ImMetrics.startTimer();
        long deliveryNowMs = System.currentTimeMillis();

        // 1. 收集有效消息、接收方与仅发送者同步目标，记录投递等待耗时。
        BatchTargets targets = collectBatchTargets(messages, deliveryNowMs);
        if (targets.validMessages().isEmpty()) {
            return;
        }

        // 2. 批量查路由并按目标 gatewayNode 聚合直推请求，同节点多条消息合帧派发。
        Map<String, List<RouteSnapshot>> routesByUser = findUsersRoutes(
                targets.receiverUsers(), targets.senderOnlyUsers());
        BatchDispatchPlan dispatchPlan = dispatchBatchRequests(targets.validMessages(), routesByUser);

        // 3. 汇总接收方各节点投递结果，瞬态/熔断失败不阻塞，按开关门控转离线推送。
        collectReceiverOutcomes(dispatchPlan.receiverDeliveries(), dispatchPlan.offlineEvents());

        // 4. 发件人多端在线同步以异步回调收口，避免阻塞投递热线程。
        observeSenderSyncs(dispatchPlan.senderSyncs());

        // 5. 记录直推阶段耗时并仅经 OfflinePushEventProducer 批量发布离线事件。
        ImMetrics.messageStageLatency(OpsConstants.STAGE_ROUTE_AND_DIRECT_PUSH, System.nanoTime() - routePushStart);
        emitOfflineEvents(dispatchPlan.offlineEvents());
    }

    private BatchTargets collectBatchTargets(List<Message> messages, long deliveryNowMs) {
        List<Message> validMessages = new ArrayList<>(messages.size());
        Set<String> receiverUsers = new LinkedHashSet<>();
        Set<String> senderOnlyUsers = new LinkedHashSet<>();
        for (Message message : messages) {
            if (message == null) {
                continue;
            }
            long originTs = message.getCreateTime() != null && message.getCreateTime() > 0L
                    ? message.getCreateTime()
                    : message.getGatewayRecvAtMs();
            if (originTs > 0L) {
                ImMetrics.messageStageDeltaMs(OpsConstants.STAGE_DELIVERY_QUEUE_WAIT, deliveryNowMs - originTs);
            }
            validMessages.add(message);
            for (String target : resolveTargets(message)) {
                receiverUsers.add(target);
                senderOnlyUsers.remove(target);
            }
            if (shouldSyncSenderOnline(message)) {
                String senderId = message.getSenderId();
                if (!receiverUsers.contains(senderId)) {
                    senderOnlyUsers.add(senderId);
                }
            }
        }
        return new BatchTargets(validMessages, receiverUsers, senderOnlyUsers);
    }

    private BatchDispatchPlan dispatchBatchRequests(
            List<Message> validMessages,
            Map<String, List<RouteSnapshot>> routesByUser) {
        List<PendingReceiverDelivery> receiverDeliveries = new ArrayList<>(validMessages.size());
        List<PendingSenderSync> senderSyncs = new ArrayList<>(validMessages.size());
        List<KeyedMessage<OfflinePushEvent>> offlineEvents = new ArrayList<>();
        Map<String, List<PendingNodeRequest>> batchedNodeRequests = new LinkedHashMap<>();
        boolean batchTransportCapable = gatewayPushTransport instanceof AsyncGatewayPushTransport asyncTransport
                && gatewayPushTransport.isAvailable()
                && asyncTransport.supportsBatchDelivery();

        for (Message message : validMessages) {
            for (String userId : resolveTargets(message)) {
                List<RouteSnapshot> routes = routesByUser.getOrDefault(userId, List.of());
                if (routes == null || routes.isEmpty()) {
                    // 无在线路由快照时按 ROUTE_ABSENT 收集离线推送（受 needOfflinePush 开关门控）。
                    collectOfflinePushIfNeeded(offlineEvents, userId, message, OfflinePushTriggerReason.ROUTE_ABSENT);
                    continue;
                }
                Map<String, List<RouteSnapshot>> routesByNode = groupRoutesByNode(routes);
                List<CompletableFuture<NodeDispatchOutcome>> nodeFutures = new ArrayList<>(routesByNode.size());
                for (Map.Entry<String, List<RouteSnapshot>> entry : routesByNode.entrySet()) {
                    DispatchMessageReq req = buildDispatchReq(userId, entry.getValue(), message);
                    nodeFutures.add(enqueueOrDispatch(entry.getKey(), req, batchTransportCapable, batchedNodeRequests));
                }
                receiverDeliveries.add(new PendingReceiverDelivery(userId, message, nodeFutures));
            }
            if (shouldSyncSenderOnline(message)) {
                String senderId = message.getSenderId();
                List<RouteSnapshot> senderRoutes = routesByUser.getOrDefault(senderId, List.of());
                if (senderRoutes != null && !senderRoutes.isEmpty()) {
                    Map<String, List<RouteSnapshot>> routesByNode = groupRoutesByNode(senderRoutes);
                    for (Map.Entry<String, List<RouteSnapshot>> entry : routesByNode.entrySet()) {
                        try {
                            DispatchMessageReq req = buildDispatchReq(senderId, entry.getValue(), message);
                            senderSyncs.add(new PendingSenderSync(
                                    senderId,
                                    message.getServerMsgId(),
                                    enqueueOrDispatch(entry.getKey(), req, batchTransportCapable, batchedNodeRequests)));
                        } catch (RuntimeException exception) {
                            log.warn("event=delivery_sender_sync_dispatch_failed serverMsgId={} senderId={}",
                                    message.getServerMsgId(), senderId,
                                    SafeLogSanitizer.sanitizeThrowable(exception));
                        }
                    }
                }
            }
        }
        flushBatchedNodeRequests(batchedNodeRequests);
        return new BatchDispatchPlan(receiverDeliveries, senderSyncs, offlineEvents);
    }

    private void collectReceiverOutcomes(
            List<PendingReceiverDelivery> receiverDeliveries,
            List<KeyedMessage<OfflinePushEvent>> offlineEvents) {
        for (PendingReceiverDelivery delivery : receiverDeliveries) {
            boolean anyDelivered = false;
            NodeDispatchOutcome firstRetryable = null;

            for (CompletableFuture<NodeDispatchOutcome> future : delivery.nodeFutures()) {
                NodeDispatchOutcome outcome = future.join();
                if (outcome.delivered()) {
                    anyDelivered = true;
                } else if (outcome.retryableFailure() && firstRetryable == null) {
                    firstRetryable = outcome;
                }
            }

            if (anyDelivered) {
                if (firstRetryable != null) {
                    // 已有任意端送达时不触发离线推送，缺口由未达端重连补拉收敛并显式打点留痕。
                    ImMetrics.deliveryRetry(firstRetryable.failureReason().getCode(), "partial_node_gap");
                    log.warn("event=delivery_partial_node_gap userId={} serverMsgId={} failedNode={} reason={}",
                            delivery.userId(),
                            delivery.message().getServerMsgId(),
                            firstRetryable.gatewayNode(),
                            firstRetryable.failureReason().getCode());
                }
                continue;
            }
            if (firstRetryable != null) {
                fallbackToOfflineOnRetryableFailure(delivery, firstRetryable, offlineEvents);
                continue;
            }
            collectOfflinePushIfNeeded(
                    offlineEvents,
                    delivery.userId(),
                    delivery.message(),
                    OfflinePushTriggerReason.NODE_DELIVERY_FAILED);
        }
    }

    private void fallbackToOfflineOnRetryableFailure(
            PendingReceiverDelivery delivery,
            NodeDispatchOutcome failure,
            List<KeyedMessage<OfflinePushEvent>> offlineEvents) {
        // 持久消息已落历史库；瞬态/熔断失败直接按开关门控转离线推送，离线端经推送与重连补拉收敛。
        ImMetrics.deliveryRetry(failure.failureReason().getCode(), "offline_fallback");
        log.warn("event=delivery_retryable_failure_offline_fallback userId={} serverMsgId={} failedNode={} reason={} detail={}",
                delivery.userId(),
                delivery.message().getServerMsgId(),
                failure.gatewayNode(),
                failure.failureReason().getCode(),
                SafeLogSanitizer.sanitizeIdentifier(failure.detail()));
        collectOfflinePushIfNeeded(
                offlineEvents,
                delivery.userId(),
                delivery.message(),
                OfflinePushTriggerReason.NODE_DELIVERY_FAILED);
    }

    private void observeSenderSyncs(List<PendingSenderSync> senderSyncs) {
        for (PendingSenderSync senderSync : senderSyncs) {
            senderSync.future().whenComplete((ignored, throwable) -> {
                if (throwable != null) {
                    log.warn("event=delivery_sender_sync_failed serverMsgId={} senderId={}",
                            senderSync.serverMsgId(), senderSync.senderId(),
                            SafeLogSanitizer.sanitizeThrowable(throwable));
                }
            });
        }
    }

    private boolean shouldSyncSenderOnline(Message message) {
        if (message.getChatType() != ChatType.PRIVATE) {
            return false;
        }
        if (message.getOptions() != null && Boolean.TRUE.equals(message.getOptions().getNotification())) {
            return false;
        }
        String senderId = message.getSenderId();
        return senderId != null && !senderId.isBlank() && !senderId.equals(message.getReceiverId());
    }

    private List<String> resolveTargets(Message message) {
        // 写扩散群消息在 postmaster 端拆解为 per-member Message（chatType=GROUP, receiverId=memberId）；
        // 读扩散群消息（SUPER_GROUP）不走在线消息直推。
        if (message.getReceiverId() == null || message.getReceiverId().isBlank()) {
            return List.of();
        }
        return List.of(message.getReceiverId());
    }

    private Map<String, List<RouteSnapshot>> groupRoutesByNode(List<RouteSnapshot> routes) {
        return routes.stream()
                .collect(Collectors.groupingBy(r ->
                        r.getGatewayNode() != null && !r.getGatewayNode().isBlank()
                                ? r.getGatewayNode() : ""));
    }

    private CompletableFuture<NodeDispatchOutcome> enqueueOrDispatch(
            String gatewayNode,
            DispatchMessageReq req,
            boolean batchTransportCapable,
            Map<String, List<PendingNodeRequest>> batchedNodeRequests) {
        if (batchTransportCapable && !gatewayNode.isEmpty()) {
            CompletableFuture<NodeDispatchOutcome> promise = new CompletableFuture<>();
            batchedNodeRequests.computeIfAbsent(gatewayNode, ignored -> new ArrayList<>())
                    .add(new PendingNodeRequest(req, promise));
            return promise;
        }
        return dispatchToNodeAsync(gatewayNode, req);
    }

    private void flushBatchedNodeRequests(Map<String, List<PendingNodeRequest>> batchedNodeRequests) {
        if (batchedNodeRequests.isEmpty()) {
            return;
        }
        AsyncGatewayPushTransport asyncTransport = (AsyncGatewayPushTransport) gatewayPushTransport;
        for (Map.Entry<String, List<PendingNodeRequest>> entry : batchedNodeRequests.entrySet()) {
            flushNodeBatch(asyncTransport, entry.getKey(), entry.getValue());
        }
    }

    private void flushNodeBatch(
            AsyncGatewayPushTransport asyncTransport,
            String gatewayNode,
            List<PendingNodeRequest> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        if (items.size() == 1) {
            // 单条请求直接走单推通道，避免批量封包开销。
            PendingNodeRequest single = items.get(0);
            dispatchToNodeAsync(gatewayNode, single.req()).whenComplete((outcome, throwable) -> {
                if (throwable != null) {
                    single.promise().completeExceptionally(throwable);
                } else {
                    single.promise().complete(outcome);
                }
            });
            return;
        }
        long startedAt = ImMetrics.startTimer();
        List<DispatchMessageReq> reqs = new ArrayList<>(items.size());
        for (PendingNodeRequest item : items) {
            reqs.add(item.req());
        }
        CompletableFuture<List<GatewayPushResult>> batchFuture =
                asyncTransport.pushDeliveryBatchAsync(gatewayNode, reqs);
        if (batchFuture == null) {
            // 传输层拒绝或降级批推时退回逐条异步直推。
            for (PendingNodeRequest item : items) {
                dispatchToNodeAsync(gatewayNode, item.req()).whenComplete((outcome, throwable) -> {
                    if (throwable != null) {
                        item.promise().completeExceptionally(throwable);
                    } else {
                        item.promise().complete(outcome);
                    }
                });
            }
            return;
        }
        batchFuture.whenComplete((results, throwable) -> {
            if (throwable != null) {
                String detail = gatewayNode + ":" + throwable.getClass().getSimpleName();
                for (PendingNodeRequest item : items) {
                    ImMetrics.directPush(OpsConstants.RESULT_FALLBACK, startedAt);
                    ImMetrics.postmasterPushByTarget(gatewayNode, OpsConstants.RESULT_FALLBACK, startedAt);
                    item.promise().complete(NodeDispatchOutcome.retryable(
                            gatewayNode, GatewayPushFailureReason.TRANSPORT_ERROR, detail));
                }
                return;
            }
            for (int i = 0; i < items.size(); i++) {
                GatewayPushResult raw = (results != null && i < results.size()) ? results.get(i) : null;
                GatewayPushResult normalized = raw == null
                        ? GatewayPushResult.fallback(GatewayPushFailureReason.EMPTY_RESPONSE, "null_result")
                        : raw;
                String label = metricLabel(normalized);
                ImMetrics.directPush(label, startedAt);
                ImMetrics.postmasterPushByTarget(gatewayNode, label, startedAt);
                items.get(i).promise().complete(NodeDispatchOutcome.fromPushResult(gatewayNode, normalized));
            }
        });
    }

    private CompletableFuture<NodeDispatchOutcome> dispatchToNodeAsync(String gatewayNode, DispatchMessageReq req) {
        // 优先按 RouteSnapshot.gatewayNode 走 Netty 直推通道；缺节点或传输不可用时再降级到 Dubbo OnlineDispatcher。
        if (!gatewayNode.isEmpty() && gatewayPushTransport != null && gatewayPushTransport.isAvailable()) {
            long startedAt = ImMetrics.startTimer();
            CompletableFuture<GatewayPushResult> future;
            try {
                future = gatewayPushTransport instanceof AsyncGatewayPushTransport asyncTransport
                        ? asyncTransport.pushDeliveryAsync(gatewayNode, req)
                        : CompletableFuture.completedFuture(gatewayPushTransport.pushDelivery(gatewayNode, req));
            } catch (RuntimeException exception) {
                ImMetrics.directPush(OpsConstants.RESULT_FALLBACK, startedAt);
                ImMetrics.postmasterPushByTarget(gatewayNode, OpsConstants.RESULT_FALLBACK, startedAt);
                return CompletableFuture.completedFuture(NodeDispatchOutcome.retryable(
                        gatewayNode,
                        GatewayPushFailureReason.TRANSPORT_ERROR,
                        gatewayNode + ":" + exception.getClass().getSimpleName()));
            }
            if (future == null) {
                ImMetrics.directPush(OpsConstants.RESULT_FALLBACK, startedAt);
                ImMetrics.postmasterPushByTarget(gatewayNode, OpsConstants.RESULT_FALLBACK, startedAt);
                return CompletableFuture.completedFuture(NodeDispatchOutcome.retryable(
                        gatewayNode,
                        GatewayPushFailureReason.EMPTY_RESPONSE,
                        gatewayNode + ":null_future"));
            }
            return future.handle((pushResult, throwable) -> {
                if (throwable != null) {
                    ImMetrics.directPush(OpsConstants.RESULT_FALLBACK, startedAt);
                    ImMetrics.postmasterPushByTarget(gatewayNode, OpsConstants.RESULT_FALLBACK, startedAt);
                    return NodeDispatchOutcome.retryable(
                            gatewayNode,
                            GatewayPushFailureReason.TRANSPORT_ERROR,
                            gatewayNode + ":" + throwable.getClass().getSimpleName());
                }
                GatewayPushResult normalized = pushResult == null
                        ? GatewayPushResult.fallback(GatewayPushFailureReason.EMPTY_RESPONSE, "null_result")
                        : pushResult;
                String label = metricLabel(normalized);
                ImMetrics.directPush(label, startedAt);
                ImMetrics.postmasterPushByTarget(gatewayNode, label, startedAt);
                return NodeDispatchOutcome.fromPushResult(gatewayNode, normalized);
            });
        }
        if (onlineDispatcher == null) {
            return CompletableFuture.completedFuture(NodeDispatchOutcome.notDelivered());
        }
        // 降级：缺少 gatewayNode 或未启用网关直推时，回退至 Dubbo OnlineDispatcher
        try {
            DispatchMessageResp resp = onlineDispatcher.dispatchMessage(req);
            return CompletableFuture.completedFuture(hasSuccessfulDispatch(resp)
                    ? NodeDispatchOutcome.deliveredOutcome()
                    : NodeDispatchOutcome.notDelivered());
        } catch (RuntimeException exception) {
            return CompletableFuture.completedFuture(NodeDispatchOutcome.retryable(
                    gatewayNode,
                    GatewayPushFailureReason.TRANSPORT_ERROR,
                    "dubbo:" + exception.getClass().getSimpleName()));
        }
    }

    private Map<String, List<RouteSnapshot>> findUsersRoutes(
            Collection<String> receiverUsers,
            Collection<String> senderOnlyUsers) {
        if ((receiverUsers == null || receiverUsers.isEmpty())
                && (senderOnlyUsers == null || senderOnlyUsers.isEmpty())) {
            return Map.of();
        }
        // 优先走本地直连 Redis 的 OnlineRouteService 批量管道查询，仅在未装配时回退逐用户 Dubbo RPC。
        if (onlineRouteService != null) {
            Set<String> allUsers = new LinkedHashSet<>();
            if (receiverUsers != null) {
                allUsers.addAll(receiverUsers);
            }
            if (senderOnlyUsers != null) {
                allUsers.addAll(senderOnlyUsers);
            }
            if (allUsers.size() == 1) {
                String single = allUsers.iterator().next();
                List<RouteSnapshot> routes = onlineRouteService.findByUser(single);
                return Map.of(single, routes == null ? List.of() : routes);
            }
            Map<String, List<RouteSnapshot>> batch = onlineRouteService.findByUsers(allUsers);
            return batch == null ? Map.of() : batch;
        }
        if (onlineRouteQueryService == null) {
            return Map.of();
        }
        Map<String, List<RouteSnapshot>> result = new LinkedHashMap<>();
        if (receiverUsers != null) {
            for (String userId : receiverUsers) {
                List<RouteSnapshot> routes = onlineRouteQueryService.findByUser(userId);
                result.put(userId, routes == null ? List.of() : routes);
            }
        }
        if (senderOnlyUsers != null) {
            for (String senderId : senderOnlyUsers) {
                try {
                    List<RouteSnapshot> routes = onlineRouteQueryService.findByUser(senderId);
                    result.put(senderId, routes == null ? List.of() : routes);
                } catch (RuntimeException exception) {
                    log.warn("event=delivery_sender_sync_route_lookup_failed senderId={}",
                            senderId, SafeLogSanitizer.sanitizeThrowable(exception));
                }
            }
        }
        return result;
    }

    private void emitOfflineEvents(List<KeyedMessage<OfflinePushEvent>> offlineEvents) {
        if (offlineEvents.isEmpty()) {
            return;
        }
        if (offlineEvents.size() == 1) {
            KeyedMessage<OfflinePushEvent> single = offlineEvents.get(0);
            offlinePushProducer.publish(single.key(), single.payload());
            return;
        }
        offlinePushProducer.publishBatch(offlineEvents);
    }

    private void collectOfflinePushIfNeeded(
            List<KeyedMessage<OfflinePushEvent>> target,
            String userId,
            Message message,
            OfflinePushTriggerReason reason) {
        if (!needsOfflinePush(message)) {
            return;
        }
        target.add(new KeyedMessage<>(userId, offlinePushEventFactory.create(userId, message, reason)));
    }

    private String metricLabel(GatewayPushResult result) {
        if (!result.transportReachable()) {
            return "fallback";
        }
        return switch (result.status()) {
            case DELIVERED -> "delivered";
            case NO_CONN -> "no_conn";
            case UNWRITABLE -> "unwritable";
            case REJECTED -> "rejected";
            case FAILED -> "failed";
        };
    }

    private DispatchMessageReq buildDispatchReq(String userId, List<RouteSnapshot> nodeRoutes, Message message) {
        List<String> connectionIds = nodeRoutes.stream()
                .map(RouteSnapshot::getConnectionId)
                .filter(connectionId -> connectionId != null && !connectionId.isBlank())
                .distinct()
                .toList();
        return buildDispatchReqForConnections(userId, connectionIds, message);
    }

    private DispatchMessageReq buildDispatchReqForConnections(String userId, List<String> connectionIds, Message message) {
        DispatchMessageReq req = new DispatchMessageReq();
        req.setUserId(userId);
        req.setPayload(toDispatchPayload(message));
        req.setConnectionIds(connectionIds);
        return req;
    }

    private static Message copyWithReceiver(Message source, String receiverId) {
        Message copy = new Message();
        copy.setClientMsgId(source.getClientMsgId());
        copy.setServerMsgId(source.getServerMsgId());
        copy.setSenderId(source.getSenderId());
        copy.setSenderNickName(source.getSenderNickName());
        copy.setSenderAvatar(source.getSenderAvatar());
        copy.setReceiverId(receiverId);
        copy.setGroupId(source.getGroupId());
        copy.setContent(source.getContent());
        copy.setContentType(source.getContentType());
        copy.setChatType(source.getChatType());
        copy.setSendTime(source.getSendTime());
        copy.setCreateTime(source.getCreateTime());
        copy.setStatus(source.getStatus());
        copy.setPlatformType(source.getPlatformType());
        copy.setAttributes(source.getAttributes());
        copy.setUniqueId(source.getUniqueId());
        copy.setSource(source.getSource());
        copy.setOptions(source.getOptions());
        copy.setOfflinePushInfo(source.getOfflinePushInfo());
        copy.setMembershipVersion(source.getMembershipVersion());
        copy.setSeq(source.getSeq());
        copy.setConversationId(source.getConversationId());
        copy.setGatewayRecvAtMs(source.getGatewayRecvAtMs());
        copy.setPayloadFingerprint(source.getPayloadFingerprint());
        return copy;
    }

    private boolean hasSuccessfulDispatch(DispatchMessageResp resp) {
        if (resp == null || resp.getResults() == null || resp.getResults().isEmpty()) {
            return false;
        }
        for (DispatchResult result : resp.getResults()) {
            if (result.isSuccess()) {
                return true;
            }
        }
        return false;
    }

    private boolean needsOfflinePush(Message message) {
        return message.getOptions() != null
                && Boolean.TRUE.equals(message.getOptions().getNeedOfflinePush());
    }

    private DispatchPayload toDispatchPayload(Message message) {
        DispatchPayload payload = new DispatchPayload();
        payload.setMsg(message);
        payload.setDeliveryId(message.getServerMsgId());
        return payload;
    }

    private record BatchTargets(
            List<Message> validMessages,
            Set<String> receiverUsers,
            Set<String> senderOnlyUsers) {
    }

    private record BatchDispatchPlan(
            List<PendingReceiverDelivery> receiverDeliveries,
            List<PendingSenderSync> senderSyncs,
            List<KeyedMessage<OfflinePushEvent>> offlineEvents) {
    }

    private record MemberNodeTarget(
            String gatewayNode,
            List<String> connectionIds) {
    }

    private record PendingNodeRequest(
            DispatchMessageReq req,
            CompletableFuture<NodeDispatchOutcome> promise) {
    }

    private record PendingReceiverDelivery(
            String userId,
            Message message,
            List<CompletableFuture<NodeDispatchOutcome>> nodeFutures) {
    }

    private record PendingSenderSync(
            String senderId,
            String serverMsgId,
            CompletableFuture<NodeDispatchOutcome> future) {
    }

    private record NodeDispatchOutcome(
            boolean delivered,
            boolean retryableFailure,
            String gatewayNode,
            GatewayPushFailureReason failureReason,
            String detail) {
        private static NodeDispatchOutcome fromPushResult(String gatewayNode, GatewayPushResult result) {
            if (result.isDelivered()) {
                return deliveredOutcome();
            }
            if (result.isRetryableFailure()) {
                return retryable(gatewayNode, result.failureReason(), gatewayNode + ":" + result.detail());
            }
            return notDelivered();
        }

        private static NodeDispatchOutcome deliveredOutcome() {
            return new NodeDispatchOutcome(true, false, "", GatewayPushFailureReason.NONE, null);
        }

        private static NodeDispatchOutcome retryable(
                String gatewayNode,
                GatewayPushFailureReason failureReason,
                String detail) {
            GatewayPushFailureReason resolved = failureReason == null
                    ? GatewayPushFailureReason.TRANSPORT_ERROR
                    : failureReason;
            return new NodeDispatchOutcome(false, true, gatewayNode == null ? "" : gatewayNode, resolved, detail);
        }

        private static NodeDispatchOutcome notDelivered() {
            return new NodeDispatchOutcome(false, false, "", GatewayPushFailureReason.NONE, null);
        }
    }

    /**
     * 分片微批排空 Worker：每个分片独占一条守护线程与有界 {@link ArrayBlockingQueue}，
     * 低负载零额外 linger 立即唤醒投递，高负载按 {@code maxBatchSize} 一次排空合批投递。
     */
    private final class ShardWorker implements Runnable {

        private final int shardIndex;
        private final ArrayBlockingQueue<Message> queue;
        private final int maxBatchSize;
        private final Thread thread;
        private volatile boolean draining;
        private volatile boolean forceStop;

        private ShardWorker(int shardIndex, int queueCapacity, int maxBatchSize) {
            this.shardIndex = shardIndex;
            this.queue = new ArrayBlockingQueue<>(queueCapacity);
            this.maxBatchSize = maxBatchSize;
            this.thread = new Thread(this, "postmaster-online-delivery-shard-" + shardIndex);
            this.thread.setDaemon(true);
        }

        private void start() {
            thread.start();
        }

        private boolean offer(Message message) {
            return queue.offer(message);
        }

        private boolean remove(Message message) {
            return queue.remove(message);
        }

        private int queuedCount() {
            return queue.size();
        }

        private int shardIndex() {
            return shardIndex;
        }

        private boolean isAlive() {
            return thread.isAlive();
        }

        private void beginDrain() {
            boolean first = !this.draining;
            this.draining = true;
            if (first && thread.isAlive()) {
                queue.offer(DRAIN_WAKEUP_SENTINEL);
            }
        }

        private void forceInterrupt() {
            this.forceStop = true;
            thread.interrupt();
        }

        private boolean awaitTermination(long remainingNanos) {
            if (!thread.isAlive()) {
                return true;
            }
            if (remainingNanos <= 0L) {
                return false;
            }
            long millis = remainingNanos / 1_000_000L;
            int nanos = (int) (remainingNanos % 1_000_000L);
            try {
                thread.join(millis, nanos);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return !thread.isAlive();
            }
            return !thread.isAlive();
        }

        private int drainRemaining(List<Message> target) {
            List<Message> drained = new ArrayList<>();
            queue.drainTo(drained);
            int realCount = 0;
            for (Message message : drained) {
                if (message != null && message != DRAIN_WAKEUP_SENTINEL) {
                    target.add(message);
                    realCount++;
                }
            }
            return realCount;
        }

        @Override
        public void run() {
            while (!forceStop) {
                try {
                    Message first;
                    if (draining) {
                        first = queue.poll();
                        if (first == null) {
                            break;
                        }
                    } else {
                        first = queue.take();
                    }
                    if (first == DRAIN_WAKEUP_SENTINEL) {
                        continue;
                    }
                    int estimatedSize = Math.min(maxBatchSize, Math.max(1, queue.size() + 1));
                    List<Message> batch = new ArrayList<>(estimatedSize);
                    batch.add(first);
                    if (maxBatchSize > 1) {
                        queue.drainTo(batch, maxBatchSize - 1);
                    }
                    removeWakeupSentinels(batch);
                    if (!batch.isEmpty()) {
                        executeAsyncSafely(batch);
                    }
                } catch (InterruptedException interrupted) {
                    if (forceStop || !draining) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }

        private static void removeWakeupSentinels(List<Message> batch) {
            for (int i = batch.size() - 1; i >= 0; i--) {
                if (batch.get(i) == DRAIN_WAKEUP_SENTINEL) {
                    batch.remove(i);
                }
            }
        }
    }
}
