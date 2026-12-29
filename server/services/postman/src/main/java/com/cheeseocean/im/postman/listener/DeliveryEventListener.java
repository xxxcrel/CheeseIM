package com.cheeseocean.im.postman.listener;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageResp;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchPayload;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchResult;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.GatewayPushStatus;
import com.cheeseocean.im.common.api.enums.OfflinePushTriggerReason;
import com.cheeseocean.im.common.api.event.OfflinePushEvent;
import com.cheeseocean.im.common.api.protocol.ProtoMessageMapper;
import com.cheeseocean.im.common.api.protocol.QueueMessageMapper;
import com.cheeseocean.im.common.api.route.OnlineRouteQueryService;
import com.cheeseocean.im.common.api.dispatch.OnlineDispatcher;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.gateway.AsyncGatewayPushTransport;
import com.cheeseocean.im.common.core.gateway.GatewayPushFailureReason;
import com.cheeseocean.im.common.core.gateway.GatewayPushResult;
import com.cheeseocean.im.common.core.gateway.GatewayPushTransport;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import com.cheeseocean.im.common.core.push.OfflinePushEventFactory;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.queue.annotation.QueueListener;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import com.cheeseocean.im.common.core.util.ConversationIdUtil;
import com.cheeseocean.im.postman.sender.OfflinePushEventProducer;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

/**
 * {@code DELIVERY} 队列消费者，按微批聚合路由查询并在多路复用直连通道上并发管道化投递至目标
 * {@code postoffice} 节点，离线时批量触发 {@code OFFLINE_PUSH} 交由 {@code postbox} 处理。
 *
 * @author xxxcrel
 */
@Component
public class DeliveryEventListener {

    private static final Logger log = CommonLoggers.POSTMAN;
    private static final long BACKPRESSURE_RETRY_MAX_WAIT_MS = 1_200L;
    private static final long BACKPRESSURE_DEFAULT_WAIT_MS = 200L;
    private static final long CIRCUIT_OPEN_SAFETY_MARGIN_MS = 50L;
    private static final String ATTR_DELIVERY_RETRY_COUNT = "_cheeseim_delivery_retry_count";
    private static final String ATTR_DELIVERY_FIRST_RETRY_MS = "_cheeseim_delivery_first_retry_ms";
    private static final int DEFAULT_MAX_PARTIAL_REQUEUE_ATTEMPTS = 3;
    private static final long MAX_PARTIAL_REQUEUE_ELAPSED_MS = 10_000L;
    private static final long PARTIAL_REQUEUE_BASE_BACKOFF_MS = 50L;
    private static final long PARTIAL_REQUEUE_MAX_BACKOFF_MS = 400L;

    private final OnlineRouteQueryService onlineRouteQueryService;
    private final OnlineRouteService onlineRouteService;
    private final OnlineDispatcher onlineDispatcher;
    private final OfflinePushEventProducer offlinePushProducer;
    private final GatewayPushTransport gatewayPushTransport;
    private final OfflinePushEventFactory offlinePushEventFactory;
    private final QueueAdapter queueAdapter;

    public DeliveryEventListener(
            OnlineRouteQueryService onlineRouteQueryService,
            ObjectProvider<OnlineRouteService> onlineRouteServiceProvider,
            OnlineDispatcher onlineDispatcher,
            OfflinePushEventProducer offlinePushProducer,
            ObjectProvider<GatewayPushTransport> gatewayPushTransportProvider,
            OfflinePushEventFactory offlinePushEventFactory,
            ObjectProvider<QueueAdapter> queueAdapterProvider) {
        this.onlineRouteQueryService = onlineRouteQueryService;
        this.onlineRouteService = onlineRouteServiceProvider == null ? null : onlineRouteServiceProvider.getIfAvailable();
        this.onlineDispatcher = onlineDispatcher;
        this.offlinePushProducer = offlinePushProducer;
        this.gatewayPushTransport = gatewayPushTransportProvider == null ? null : gatewayPushTransportProvider.getIfAvailable();
        this.offlinePushEventFactory = offlinePushEventFactory;
        this.queueAdapter = queueAdapterProvider == null ? null : queueAdapterProvider.getIfAvailable();
    }

    @PreDestroy
    public void shutdown() {
    }

    @QueueListener(
            topic = TopicNames.DELIVERY,
            group = "push-delivery",
            batch = true,
            batchSize = 200,
            batchIntervalMs = 5,
            groupByKey = false)
    public void onBatch(List<Message> messages) {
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

    public void onMessage(Message message) {
        try {
            handle(message);
        } catch (RuntimeException exception) {
            // 路由查询、直连瞬态故障或离线事件发布失败均抛回队列容器触发有限重试/DLT。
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

    void handleBatch(List<Message> messages) {
        deliverBatch(messages, true);
    }

    /**
     * 按六个显式阶段执行批次投递：目标收集 → 批量查路由与节点合帧派发 → 接收方结果汇总
     * → 发送者多端异步同步 → 离线事件批推 → 失败分类与有界重试/降级副作用。
     */
    private void deliverBatch(List<Message> messages, boolean allowBackpressureRetry) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        long routePushStart = ImMetrics.startTimer();
        long deliveryNowMs = currentTimeMillis();

        // 1. 收集有效消息、接收方与仅发送者同步目标，记录队列等待耗时。
        BatchTargets targets = collectBatchTargets(messages, deliveryNowMs);
        if (targets.validMessages().isEmpty()) {
            return;
        }

        // 2. 批量查路由并按目标 gatewayNode 聚合直推请求，同节点多条消息合帧派发。
        Map<String, List<RouteSnapshot>> routesByUser = findUsersRoutes(
                targets.receiverUsers(), targets.senderOnlyUsers());
        BatchDispatchPlan dispatchPlan = dispatchBatchRequests(targets.validMessages(), routesByUser);

        // 3. 汇总接收方各节点投递结果，区分部分节点成功缺口、可重试失败与终态离线。
        ReceiverOutcomeSummary outcomeSummary = collectReceiverOutcomes(
                dispatchPlan.receiverDeliveries(), dispatchPlan.offlineEvents());

        // 4. 发件人多端在线同步以异步回调收口，避免阻塞消费热线程。
        observeSenderSyncs(dispatchPlan.senderSyncs());

        // 5. 记录直推阶段耗时并仅经 OfflinePushEventProducer 批量发布离线事件。
        ImMetrics.messageStageLatency(OpsConstants.STAGE_ROUTE_AND_DIRECT_PUSH, System.nanoTime() - routePushStart);
        emitOfflineEvents(dispatchPlan.offlineEvents());

        // 6. 统一分类并执行重试或重放副作用。
        if (!outcomeSummary.retryableDeliveries().isEmpty()) {
            handleRetryableFailures(
                    outcomeSummary.retryableDeliveries(),
                    outcomeSummary.primaryFailure(),
                    targets.validMessages().size(),
                    allowBackpressureRetry);
        }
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

    private ReceiverOutcomeSummary collectReceiverOutcomes(
            List<PendingReceiverDelivery> receiverDeliveries,
            List<KeyedMessage<OfflinePushEvent>> offlineEvents) {
        FailedReceiverDelivery primaryFailure = null;
        List<FailedReceiverDelivery> retryableDeliveries = new ArrayList<>();
        List<PendingReceiverDelivery> staleRouteCandidates = null;
        Set<String> usersToInvalidate = new LinkedHashSet<>();
        for (PendingReceiverDelivery delivery : receiverDeliveries) {
            boolean anyDelivered = false;
            boolean anyRouteMiss = false;
            NodeDispatchOutcome firstRetryable = null;

            for (CompletableFuture<NodeDispatchOutcome> future : delivery.nodeFutures()) {
                NodeDispatchOutcome outcome = future.join();
                anyRouteMiss |= outcome.routeMiss();
                if (outcome.delivered()) {
                    anyDelivered = true;
                } else if (outcome.retryableFailure() && firstRetryable == null) {
                    firstRetryable = outcome;
                }
            }

            if (anyDelivered) {
                if (anyRouteMiss) {
                    usersToInvalidate.add(delivery.userId());
                }
                if (firstRetryable != null) {
                    // 已有任意端送达时不触发离线推送或全量重投，缺口由未达端重连补拉收敛并显式打点留痕。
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
                FailedReceiverDelivery failed = new FailedReceiverDelivery(
                        delivery,
                        firstRetryable.gatewayNode(),
                        firstRetryable.failureReason(),
                        firstRetryable.detail());
                retryableDeliveries.add(failed);
                if (primaryFailure == null) {
                    primaryFailure = failed;
                }
                continue;
            }
            // 所有在线节点均以非可重试失败结束且无任意端送达：优先驱逐本地路由缓存并回源校验一次，避免陈旧缓存误转离线。
            if (onlineRouteService != null) {
                if (staleRouteCandidates == null) {
                    staleRouteCandidates = new ArrayList<>();
                }
                staleRouteCandidates.add(delivery);
                continue;
            }
            collectOfflinePushIfNeeded(
                    offlineEvents,
                    delivery.userId(),
                    delivery.message(),
                    OfflinePushTriggerReason.NODE_DELIVERY_FAILED);
        }
        if (staleRouteCandidates != null && !staleRouteCandidates.isEmpty()) {
            Set<String> staleUsers = new LinkedHashSet<>(staleRouteCandidates.size());
            for (PendingReceiverDelivery candidate : staleRouteCandidates) {
                staleUsers.add(candidate.userId());
            }
            onlineRouteService.invalidateLocalRoutes(staleUsers);
            Map<String, List<RouteSnapshot>> freshRoutesByUser = onlineRouteService.findByUsersFresh(staleUsers);
            for (PendingReceiverDelivery candidate : staleRouteCandidates) {
                List<RouteSnapshot> freshRoutes = freshRoutesByUser == null
                        ? List.of()
                        : freshRoutesByUser.getOrDefault(candidate.userId(), List.of());
                if (freshRoutes == null || freshRoutes.isEmpty()) {
                    collectOfflinePushIfNeeded(
                            offlineEvents,
                            candidate.userId(),
                            candidate.message(),
                            OfflinePushTriggerReason.NODE_DELIVERY_FAILED);
                    continue;
                }
                Map<String, List<RouteSnapshot>> routesByNode = groupRoutesByNode(freshRoutes);
                boolean anyDelivered = false;
                boolean anyRouteMiss = false;
                NodeDispatchOutcome firstRetryable = null;
                for (Map.Entry<String, List<RouteSnapshot>> entry : routesByNode.entrySet()) {
                    DispatchMessageReq req = buildDispatchReq(candidate.userId(), entry.getValue(), candidate.message());
                    NodeDispatchOutcome outcome = dispatchToNodeAsync(entry.getKey(), req).join();
                    anyRouteMiss |= outcome.routeMiss();
                    if (outcome.delivered()) {
                        anyDelivered = true;
                    } else if (outcome.retryableFailure() && firstRetryable == null) {
                        firstRetryable = outcome;
                    }
                }
                if (anyDelivered) {
                    if (anyRouteMiss) {
                        usersToInvalidate.add(candidate.userId());
                    }
                    continue;
                }
                if (firstRetryable != null) {
                    FailedReceiverDelivery failed = new FailedReceiverDelivery(
                            candidate,
                            firstRetryable.gatewayNode(),
                            firstRetryable.failureReason(),
                            firstRetryable.detail());
                    retryableDeliveries.add(failed);
                    if (primaryFailure == null) {
                        primaryFailure = failed;
                    }
                    continue;
                }
                collectOfflinePushIfNeeded(
                        offlineEvents,
                        candidate.userId(),
                        candidate.message(),
                        OfflinePushTriggerReason.NODE_DELIVERY_FAILED);
            }
        }
        if (onlineRouteService != null) {
            for (FailedReceiverDelivery failed : retryableDeliveries) {
                usersToInvalidate.add(failed.delivery().userId());
            }
            if (!usersToInvalidate.isEmpty()) {
                onlineRouteService.invalidateLocalRoutes(usersToInvalidate);
            }
        }
        return new ReceiverOutcomeSummary(primaryFailure, retryableDeliveries);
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

    private void handleRetryableFailures(
            List<FailedReceiverDelivery> retryableDeliveries,
            FailedReceiverDelivery primaryFailure,
            int batchSize,
            boolean allowBackpressureRetry) {
        if (queueAdapter != null && requeuePartialFailures(retryableDeliveries)) {
            log.warn("event=delivery_batch_transient_requeued failedCount={} batchSize={} reason={} detail={}",
                    retryableDeliveries.size(),
                    batchSize,
                    primaryFailure.failureReason().getCode(),
                    SafeLogSanitizer.sanitizeIdentifier(primaryFailure.detail()));
            return;
        }
        // 定向重投不可用或失败后，仅在类型化背压（BACKPRESSURE）且允许一次重试时原地短暂退避重投；失败则抛回容器触发整批重放。
        if (allowBackpressureRetry && primaryFailure.failureReason().isBackpressure()) {
            long waitMs = computeBackpressureWaitMillis(primaryFailure);
            ImMetrics.deliveryRetry(primaryFailure.failureReason().getCode(), "in_place_retry");
            log.warn("event=delivery_backpressure_in_place_retry waitMs={} failedCount={} batchSize={} reason={} detail={}",
                    waitMs,
                    retryableDeliveries.size(),
                    batchSize,
                    primaryFailure.failureReason().getCode(),
                    SafeLogSanitizer.sanitizeIdentifier(primaryFailure.detail()));
            sleepBackpressure(waitMs);
            List<Message> retryMessages = new ArrayList<>(retryableDeliveries.size());
            for (FailedReceiverDelivery failed : retryableDeliveries) {
                retryMessages.add(failed.delivery().message());
            }
            deliverBatch(retryMessages, false);
            return;
        }
        ImMetrics.deliveryRetry(primaryFailure.failureReason().getCode(), "full_batch_replay");
        throw new IllegalStateException("Direct gateway push retryable failure: " + primaryFailure.detail());
    }

    long computeBackpressureWaitMillis(FailedReceiverDelivery failure) {
        if (failure != null
                && failure.failureReason() == GatewayPushFailureReason.CIRCUIT_OPEN
                && gatewayPushTransport instanceof AsyncGatewayPushTransport asyncTransport) {
            long remaining = asyncTransport.remainingCircuitOpenMillis(failure.gatewayNode());
            if (remaining > 0L) {
                return Math.min(remaining + CIRCUIT_OPEN_SAFETY_MARGIN_MS, BACKPRESSURE_RETRY_MAX_WAIT_MS);
            }
        }
        return BACKPRESSURE_DEFAULT_WAIT_MS;
    }

    long currentTimeMillis() {
        return System.currentTimeMillis();
    }

    void sleepBackpressure(long waitMs) {
        if (waitMs <= 0L) {
            return;
        }
        try {
            Thread.sleep(waitMs);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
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
        // 写扩散群消息已在 postmaster 端拆解为 per-member DeliveryEvent（chatType=GROUP, receiverId=memberId）；
        // 读扩散群消息（SUPER_GROUP）不进入 DELIVERY 队列。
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
            String gatewayNode = entry.getKey();
            List<PendingNodeRequest> items = entry.getValue();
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
                continue;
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
                continue;
            }
            batchFuture.whenComplete((results, throwable) -> {
                if (throwable != null) {
                    String detail = gatewayNode + ":" + throwable.getClass().getSimpleName();
                    for (PendingNodeRequest item : items) {
                        ImMetrics.directPush(OpsConstants.RESULT_FALLBACK, startedAt);
                        ImMetrics.postmanPushByTarget(gatewayNode, OpsConstants.RESULT_FALLBACK, startedAt);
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
                    ImMetrics.postmanPushByTarget(gatewayNode, label, startedAt);
                    items.get(i).promise().complete(NodeDispatchOutcome.fromPushResult(gatewayNode, normalized));
                }
            });
        }
    }

    private boolean requeuePartialFailures(List<FailedReceiverDelivery> failedDeliveries) {
        try {
            long now = currentTimeMillis();
            List<KeyedMessage<byte[]>> retryPayloads = new ArrayList<>(failedDeliveries.size());
            List<KeyedMessage<OfflinePushEvent>> exhaustedOfflineEvents = new ArrayList<>();
            long maxBackoffMs = 0L;
            for (FailedReceiverDelivery item : failedDeliveries) {
                PendingReceiverDelivery failed = item.delivery();
                int currentAttempt = parseRetryCount(failed.message());
                long firstRetryMs = parseFirstRetryAtMs(failed.message());
                RequeueDecision decision = decideRequeueAction(item.failureReason(), currentAttempt, firstRetryMs, now);
                if (decision == RequeueDecision.OFFLINE_FALLBACK) {
                    ImMetrics.deliveryRetry(item.failureReason().getCode(), "offline_fallback");
                    log.warn("event=delivery_requeue_budget_exhausted userId={} serverMsgId={} attempts={} elapsedMs={} reason={} detail={}",
                            failed.userId(),
                            failed.message().getServerMsgId(),
                            currentAttempt,
                            firstRetryMs > 0L ? (now - firstRetryMs) : 0L,
                            item.failureReason().getCode(),
                            SafeLogSanitizer.sanitizeIdentifier(item.detail()));
                    // 预算耗尽仍受 needOfflinePush 开关门控，不将所有失败强制改为离线推送。
                    collectOfflinePushIfNeeded(
                            exhaustedOfflineEvents,
                            failed.userId(),
                            failed.message(),
                            OfflinePushTriggerReason.NODE_DELIVERY_FAILED);
                    continue;
                }
                int nextAttempt = currentAttempt + 1;
                long effectiveFirstRetryMs = firstRetryMs > 0L ? firstRetryMs : now;
                long itemBackoffMs = computeTargetedRequeueBackoffMillis(item, nextAttempt);
                if (itemBackoffMs > maxBackoffMs) {
                    maxBackoffMs = itemBackoffMs;
                }
                // 复制消息并写入重投元数据，避免污染成功目标或原地重试共享的原消息实例。
                Message retryCopy = withRetryMetadata(failed.message(), nextAttempt, effectiveFirstRetryMs);
                byte[] bytes = QueueMessageMapper.toProto(retryCopy).toByteArray();
                // 保持原始 DELIVERY 分区键（群聊 g:{groupId}:{memberId}，单聊会话键）与原消息身份。
                String partitionKey = resolveDeliveryPartitionKey(failed.message(), failed.userId());
                retryPayloads.add(new KeyedMessage<>(partitionKey, bytes));
                ImMetrics.deliveryRetry(item.failureReason().getCode(), "targeted_requeue");
            }
            emitOfflineEvents(exhaustedOfflineEvents);
            if (retryPayloads.isEmpty()) {
                return true;
            }
            // 定向重投前执行有界退避，避免背压/熔断窗口下零延迟热循环放大队列流量。
            sleepBackpressure(maxBackoffMs);
            // 在返回并提交 Kafka offset 之前同步取得重投 broker ACK；发布失败直接返回 false 交由 Kafka 回滚重试，杜绝静默丢消息。
            if (retryPayloads.size() == 1) {
                KeyedMessage<byte[]> single = retryPayloads.get(0);
                queueAdapter.send(TopicNames.DELIVERY, single.key(), single.payload());
            } else {
                queueAdapter.sendBatch(TopicNames.DELIVERY, retryPayloads);
            }
            return true;
        } catch (RuntimeException exception) {
            log.warn("event=delivery_partial_requeue_failed count={}",
                    failedDeliveries.size(), SafeLogSanitizer.sanitizeThrowable(exception));
            return false;
        }
    }

    /**
     * 统一判定可重试投递失败的定向重投资格：结合失败原因预算、已重试次数、首次失败时间与当前时间。
     */
    static RequeueDecision decideRequeueAction(
            GatewayPushFailureReason failureReason,
            int currentAttempt,
            long firstRetryAtMs,
            long nowMs) {
        GatewayPushFailureReason resolved = failureReason == null
                ? GatewayPushFailureReason.TRANSPORT_ERROR
                : failureReason;
        int maxAttempts = resolved.maxTargetedRequeueAttempts(DEFAULT_MAX_PARTIAL_REQUEUE_ATTEMPTS);
        boolean elapsedExceeded = firstRetryAtMs > 0L && (nowMs - firstRetryAtMs) >= MAX_PARTIAL_REQUEUE_ELAPSED_MS;
        return (currentAttempt >= maxAttempts || elapsedExceeded)
                ? RequeueDecision.OFFLINE_FALLBACK
                : RequeueDecision.TARGETED_REQUEUE;
    }

    /**
     * 单条投递失败的节点本地重投决策（仅内存流转，不跨进程序列化）。
     */
    enum RequeueDecision {
        TARGETED_REQUEUE("定向重投"),
        OFFLINE_FALLBACK("预算耗尽转离线资格判定");

        private final String desc;

        RequeueDecision(String desc) {
            this.desc = desc;
        }

        String getDesc() {
            return desc;
        }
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

    private record ReceiverOutcomeSummary(
            FailedReceiverDelivery primaryFailure,
            List<FailedReceiverDelivery> retryableDeliveries) {
    }

    private record FailedReceiverDelivery(
            PendingReceiverDelivery delivery,
            String gatewayNode,
            GatewayPushFailureReason failureReason,
            String detail) {
    }

    private static String resolveDeliveryPartitionKey(Message message, String userId) {
        if (message != null && message.getChatType() == ChatType.GROUP
                && message.getGroupId() != null && !message.getGroupId().isBlank()) {
            return "g:" + message.getGroupId() + ":" + userId;
        }
        if (message != null && message.getChatType() != null) {
            String convKey = ConversationIdUtil.buildQueueKey(
                    message.getChatType(), message.getSenderId(), message.getReceiverId(), message.getGroupId());
            if (convKey != null && !convKey.isBlank()) {
                return convKey;
            }
        }
        return userId;
    }

    static int parseRetryCount(Message message) {
        if (message == null || message.getAttributes() == null) {
            return 0;
        }
        String raw = message.getAttributes().get(ATTR_DELIVERY_RETRY_COUNT);
        if (raw == null || raw.isBlank()) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    static long parseFirstRetryAtMs(Message message) {
        if (message == null || message.getAttributes() == null) {
            return 0L;
        }
        String raw = message.getAttributes().get(ATTR_DELIVERY_FIRST_RETRY_MS);
        if (raw == null || raw.isBlank()) {
            return 0L;
        }
        try {
            return Math.max(0L, Long.parseLong(raw.trim()));
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    static long computePartialRequeueBackoffMillis(int nextAttempt) {
        int shift = Math.min(Math.max(0, nextAttempt - 1), 4);
        return Math.min(PARTIAL_REQUEUE_BASE_BACKOFF_MS << shift, PARTIAL_REQUEUE_MAX_BACKOFF_MS);
    }

    long computeTargetedRequeueBackoffMillis(FailedReceiverDelivery item, int nextAttempt) {
        long baseBackoff = computePartialRequeueBackoffMillis(nextAttempt);
        if (item != null
                && item.failureReason() == GatewayPushFailureReason.CIRCUIT_OPEN
                && gatewayPushTransport instanceof AsyncGatewayPushTransport asyncTransport) {
            long remaining = asyncTransport.remainingCircuitOpenMillis(item.gatewayNode());
            if (remaining > 0L) {
                return Math.min(
                        Math.max(baseBackoff, remaining + CIRCUIT_OPEN_SAFETY_MARGIN_MS),
                        PARTIAL_REQUEUE_MAX_BACKOFF_MS);
            }
        }
        return baseBackoff;
    }

    private static Message withRetryMetadata(Message source, int nextAttempt, long firstRetryAtMs) {
        Message copy = ProtoMessageMapper.fromProto(ProtoMessageMapper.toProto(source));
        copy.setGatewayRecvAtMs(source.getGatewayRecvAtMs());
        Map<String, String> updatedAttributes = copy.getAttributes() == null
                ? new HashMap<>(4)
                : new HashMap<>(copy.getAttributes());
        updatedAttributes.put(ATTR_DELIVERY_RETRY_COUNT, String.valueOf(nextAttempt));
        if (firstRetryAtMs > 0L) {
            updatedAttributes.put(ATTR_DELIVERY_FIRST_RETRY_MS, String.valueOf(firstRetryAtMs));
        }
        copy.setAttributes(updatedAttributes);
        return copy;
    }

    private record PendingNodeRequest(
            DispatchMessageReq req,
            CompletableFuture<NodeDispatchOutcome> promise) {
    }

    private CompletableFuture<NodeDispatchOutcome> dispatchToNodeAsync(String gatewayNode, DispatchMessageReq req) {
        // 优先按 RouteSnapshot.gatewayNode 走 Netty 直推通道；缺节点或传输不可用时再降级到 Dubbo OnlineDispatcher。
        if (!gatewayNode.isEmpty() && gatewayPushTransport != null && gatewayPushTransport.isAvailable()) {
            long startedAt = ImMetrics.startTimer();
            CompletableFuture<GatewayPushResult> future = gatewayPushTransport instanceof AsyncGatewayPushTransport asyncTransport
                    ? asyncTransport.pushDeliveryAsync(gatewayNode, req)
                    : CompletableFuture.completedFuture(gatewayPushTransport.pushDelivery(gatewayNode, req));
            return future.thenApply(pushResult -> {
                GatewayPushResult normalized = pushResult == null
                        ? GatewayPushResult.fallback(GatewayPushFailureReason.EMPTY_RESPONSE, "null_result")
                        : pushResult;
                ImMetrics.directPush(metricLabel(normalized), startedAt);
                return NodeDispatchOutcome.fromPushResult(gatewayNode, normalized);
            });
        }
        // 降级：缺少 gatewayNode 或未启用网关直推时，回退至 Dubbo OnlineDispatcher
        DispatchMessageResp resp = onlineDispatcher.dispatchMessage(req);
        return CompletableFuture.completedFuture(hasSuccessfulDispatch(resp)
                ? NodeDispatchOutcome.deliveredOutcome()
                : NodeDispatchOutcome.notDelivered());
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
            boolean routeMiss,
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
            boolean routeMiss = result.status() == GatewayPushStatus.NO_CONN || result.isEndpointMissing();
            return new NodeDispatchOutcome(false, false, routeMiss, "", GatewayPushFailureReason.NONE, null);
        }

        private static NodeDispatchOutcome deliveredOutcome() {
            return new NodeDispatchOutcome(true, false, false, "", GatewayPushFailureReason.NONE, null);
        }

        private static NodeDispatchOutcome retryable(
                String gatewayNode,
                GatewayPushFailureReason failureReason,
                String detail) {
            GatewayPushFailureReason resolved = failureReason == null
                    ? GatewayPushFailureReason.TRANSPORT_ERROR
                    : failureReason;
            return new NodeDispatchOutcome(false, true, false, gatewayNode == null ? "" : gatewayNode, resolved, detail);
        }

        private static NodeDispatchOutcome notDelivered() {
            return new NodeDispatchOutcome(false, false, false, "", GatewayPushFailureReason.NONE, null);
        }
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
        DispatchMessageReq req = new DispatchMessageReq();
        req.setUserId(userId);
        req.setPayload(toDispatchPayload(message));
        req.setConnectionIds(nodeRoutes.stream()
                .map(RouteSnapshot::getConnectionId)
                .filter(connectionId -> connectionId != null && !connectionId.isBlank())
                .distinct()
                .toList());
        return req;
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
        payload.setMsg(stripInternalRetryAttribute(message));
        payload.setDeliveryId(message.getServerMsgId());
        return payload;
    }

    private static Message stripInternalRetryAttribute(Message message) {
        // 剥离内部投递重试计数与时间戳属性，防止队列内部元数据透传到网关或客户端。
        if (message == null || message.getAttributes() == null
                || (!message.getAttributes().containsKey(ATTR_DELIVERY_RETRY_COUNT)
                        && !message.getAttributes().containsKey(ATTR_DELIVERY_FIRST_RETRY_MS))) {
            return message;
        }
        Message sanitized = ProtoMessageMapper.fromProto(ProtoMessageMapper.toProto(message));
        sanitized.setGatewayRecvAtMs(message.getGatewayRecvAtMs());
        if (sanitized.getAttributes() != null) {
            sanitized.getAttributes().remove(ATTR_DELIVERY_RETRY_COUNT);
            sanitized.getAttributes().remove(ATTR_DELIVERY_FIRST_RETRY_MS);
        }
        return sanitized;
    }
}
