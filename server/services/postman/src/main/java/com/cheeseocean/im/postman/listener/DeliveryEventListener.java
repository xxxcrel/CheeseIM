package com.cheeseocean.im.postman.listener;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageResp;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchPayload;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchResult;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.OfflinePushTriggerReason;
import com.cheeseocean.im.common.api.event.OfflinePushEvent;
import com.cheeseocean.im.common.api.protocol.ProtoMessageMapper;
import com.cheeseocean.im.common.api.route.OnlineRouteQueryService;
import com.cheeseocean.im.common.api.rpc.OnlineDispatcher;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.gateway.AsyncGatewayPushTransport;
import com.cheeseocean.im.common.core.gateway.GatewayPushResult;
import com.cheeseocean.im.common.core.gateway.GatewayPushTransport;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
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
import org.springframework.beans.factory.annotation.Autowired;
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
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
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
    private static final int DEFAULT_MAX_PARTIAL_REQUEUE_ATTEMPTS = 3;
    private static final long PARTIAL_REQUEUE_BASE_BACKOFF_MS = 50L;
    private static final long PARTIAL_REQUEUE_MAX_BACKOFF_MS = 400L;

    private final OnlineRouteQueryService onlineRouteQueryService;
    private final OnlineRouteService onlineRouteService;
    private final OnlineDispatcher onlineDispatcher;
    private final OfflinePushEventProducer offlinePushProducer;
    private final GatewayPushTransport gatewayPushTransport;
    private final OfflinePushEventFactory offlinePushEventFactory;
    private final QueueAdapter queueAdapter;
    private final ScheduledExecutorService requeueBackoffScheduler;

    @Autowired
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
        this.gatewayPushTransport = gatewayPushTransportProvider.getIfAvailable();
        this.offlinePushEventFactory = offlinePushEventFactory;
        this.queueAdapter = queueAdapterProvider == null ? null : queueAdapterProvider.getIfAvailable();
        this.requeueBackoffScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "delivery-requeue-backoff");
            thread.setDaemon(true);
            return thread;
        });
    }

    @PreDestroy
    public void shutdown() {
        shutdownScheduler();
    }

    public DeliveryEventListener(
            OnlineRouteQueryService onlineRouteQueryService,
            ObjectProvider<OnlineRouteService> onlineRouteServiceProvider,
            OnlineDispatcher onlineDispatcher,
            OfflinePushEventProducer offlinePushProducer,
            ObjectProvider<GatewayPushTransport> gatewayPushTransportProvider,
            OfflinePushEventFactory offlinePushEventFactory) {
        this(onlineRouteQueryService, onlineRouteServiceProvider, onlineDispatcher,
                offlinePushProducer, gatewayPushTransportProvider, offlinePushEventFactory, null);
    }

    /**
     * 轻量测试与不装配直连推流器的嵌入场景构造入口。
     */
    DeliveryEventListener(
            OnlineRouteQueryService onlineRouteQueryService,
            OnlineDispatcher onlineDispatcher,
            OfflinePushEventProducer offlinePushProducer) {
        this.onlineRouteQueryService = onlineRouteQueryService;
        this.onlineRouteService = null;
        this.onlineDispatcher = onlineDispatcher;
        this.offlinePushProducer = offlinePushProducer;
        this.gatewayPushTransport = null;
        this.offlinePushEventFactory = new OfflinePushEventFactory();
        this.queueAdapter = null;
        this.requeueBackoffScheduler = null;
    }

    private void shutdownScheduler() {
        if (requeueBackoffScheduler != null) {
            requeueBackoffScheduler.shutdown();
        }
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
            log.error("批量投递事件处理失败，等待队列重试，batchSize={}", messages.size(), exception);
            throw exception;
        }
    }

    public void onMessage(Message message) {
        try {
            handle(message);
        } catch (RuntimeException exception) {
            // 路由查询、直连瞬态故障或离线事件发布失败均抛回队列容器触发有限重试/DLT。
            log.error("投递事件处理失败，等待队列重试，serverMsgId={}, receiverId={}",
                    message == null ? null : message.getServerMsgId(),
                    message == null ? null : message.getReceiverId(), exception);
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
        handleBatchInternal(messages, true);
    }

    private void handleBatchInternal(List<Message> messages, boolean allowBackpressureRetry) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        List<Message> validMessages = new ArrayList<>(messages.size());
        Set<String> receiverUsers = new LinkedHashSet<>();
        Set<String> senderOnlyUsers = new LinkedHashSet<>();
        for (Message message : messages) {
            if (message == null) {
                continue;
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
        if (validMessages.isEmpty()) {
            return;
        }

        // 1. 整批一次性查询所有接收方与发件同步方的在线路由（单 RTT Redis pipeline / 集群异步批读）。
        Map<String, List<RouteSnapshot>> routesByUser = findUsersRoutes(receiverUsers, senderOnlyUsers);

        // 2. 按目标 gatewayNode 聚合批量直推请求，同节点多条消息自动合帧降低编解码与 syscall 开销。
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
                            log.warn("单聊发件人在线同步派发失败，忽略以免影响主投递，serverMsgId={}, senderId={}",
                                    message.getServerMsgId(), senderId, exception);
                        }
                    }
                }
            }
        }
        flushBatchedNodeRequests(batchedNodeRequests);

        // 3. 收敛所有接收方直推结果；任一节点 DELIVERED 即完成，全部终态失联则转离线推送。
        String retryFailureDetail = null;
        List<PendingReceiverDelivery> retryableDeliveries = new ArrayList<>();
        for (PendingReceiverDelivery delivery : receiverDeliveries) {
            boolean anyDelivered = false;
            boolean anyRetryableFailure = false;
            String currentRetryDetail = null;

            for (CompletableFuture<NodeDispatchOutcome> future : delivery.nodeFutures()) {
                NodeDispatchOutcome outcome = future.join();
                if (outcome.delivered()) {
                    anyDelivered = true;
                } else if (outcome.retryableFailure()) {
                    anyRetryableFailure = true;
                    currentRetryDetail = outcome.detail();
                }
            }

            if (anyDelivered) {
                continue;
            }
            if (anyRetryableFailure) {
                retryableDeliveries.add(delivery);
                if (retryFailureDetail == null) {
                    retryFailureDetail = currentRetryDetail;
                }
                continue;
            }
            collectOfflinePushIfNeeded(
                    offlineEvents,
                    delivery.userId(),
                    delivery.message(),
                    OfflinePushTriggerReason.NODE_DELIVERY_FAILED);
        }

        // 4. 发件人在线同步改为异步回调收口，避免在 Kafka 消费热线程上阻塞等待最长 500ms。
        for (PendingSenderSync senderSync : senderSyncs) {
            senderSync.future().whenComplete((ignored, throwable) -> {
                if (throwable != null) {
                    log.warn("单聊发件人在线同步失败，忽略以免影响主投递，serverMsgId={}, senderId={}",
                            senderSync.serverMsgId(), senderSync.senderId(), throwable);
                }
            });
        }

        // 5. 批量发布本批触发的离线推送事件。
        emitOfflineEvents(offlineEvents);
        // 6. 瞬态失败（局部或整批）优先按有界重试计数定向重投，超限自动转 OFFLINE_PUSH 兜底，
        //    避免网关 Pod 崩溃期间整批直进 delivery.DLT 导致离线推送丢失；
        //    无队列重投能力时做一次有界退避就地重试，仍失败再抛回队列容器。
        if (!retryableDeliveries.isEmpty()) {
            if (queueAdapter != null && requeuePartialFailures(retryableDeliveries, retryFailureDetail)) {
                log.warn("批量投递出现瞬态失败，已按有界重试策略重投或转离线兜底，failed={}, batchSize={}, detail={}",
                        retryableDeliveries.size(), validMessages.size(), retryFailureDetail);
                return;
            }
            if (allowBackpressureRetry && isBackpressureDetail(retryFailureDetail)) {
                long waitMs = computeBackpressureWaitMillis(retryFailureDetail);
                log.warn("批量投递触发下游背压，退避 {}ms 后就地重试一次，failed={}, batchSize={}, detail={}",
                        waitMs, retryableDeliveries.size(), validMessages.size(), retryFailureDetail);
                sleepBackpressure(waitMs);
                List<Message> retryMessages = new ArrayList<>(retryableDeliveries.size());
                for (PendingReceiverDelivery delivery : retryableDeliveries) {
                    retryMessages.add(delivery.message());
                }
                handleBatchInternal(retryMessages, false);
                return;
            }
            throw new IllegalStateException("Direct gateway push retryable failure: " + retryFailureDetail);
        }
    }

    static boolean isBackpressureDetail(String detail) {
        if (detail == null || detail.isBlank()) {
            return false;
        }
        return detail.endsWith(":circuit_open")
                || detail.endsWith(":timeout")
                || detail.endsWith(":inflight_limit")
                || "circuit_open".equals(detail)
                || "timeout".equals(detail)
                || "inflight_limit".equals(detail);
    }

    long computeBackpressureWaitMillis(String detail) {
        if (detail != null && detail.endsWith(":circuit_open")
                && gatewayPushTransport instanceof AsyncGatewayPushTransport asyncTransport) {
            int sep = detail.lastIndexOf(':');
            String node = sep > 0 ? detail.substring(0, sep) : "";
            long remaining = asyncTransport.remainingCircuitOpenMillis(node);
            if (remaining > 0L) {
                return Math.min(remaining + CIRCUIT_OPEN_SAFETY_MARGIN_MS, BACKPRESSURE_RETRY_MAX_WAIT_MS);
            }
        }
        return BACKPRESSURE_DEFAULT_WAIT_MS;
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
                        ImMetrics.directPush("fallback", startedAt);
                        item.promise().complete(NodeDispatchOutcome.retryable(detail));
                    }
                    return;
                }
                for (int i = 0; i < items.size(); i++) {
                    GatewayPushResult raw = (results != null && i < results.size()) ? results.get(i) : null;
                    GatewayPushResult normalized = raw == null
                            ? GatewayPushResult.fallback("null_result")
                            : raw;
                    ImMetrics.directPush(metricLabel(normalized), startedAt);
                    if (normalized.isDelivered()) {
                        items.get(i).promise().complete(NodeDispatchOutcome.deliveredOutcome());
                    } else if (normalized.isRetryableFailure()) {
                        items.get(i).promise().complete(
                                NodeDispatchOutcome.retryable(gatewayNode + ":" + normalized.detail()));
                    } else {
                        items.get(i).promise().complete(NodeDispatchOutcome.notDelivered());
                    }
                }
            });
        }
    }

    private boolean requeuePartialFailures(
            List<PendingReceiverDelivery> failedDeliveries,
            String failureDetail) {
        try {
            List<KeyedMessage<byte[]>> retryPayloads = new ArrayList<>(failedDeliveries.size());
            List<KeyedMessage<OfflinePushEvent>> exhaustedOfflineEvents = new ArrayList<>();
            // 节点断路器打开或通道不可用时最多重投 1 次即转离线兜底，避免 Consul 摘除窗口内 4x 放大。
            int maxAttempts = isNodeUnreachableDetail(failureDetail) ? 1 : DEFAULT_MAX_PARTIAL_REQUEUE_ATTEMPTS;
            int maxNextAttempt = 1;
            for (PendingReceiverDelivery failed : failedDeliveries) {
                int currentAttempt = parseRetryCount(failed.message());
                if (currentAttempt >= maxAttempts) {
                    log.warn("投递局部失败重投次数已达上限，转为离线兜底并停止重投，userId={}, serverMsgId={}, attempts={}",
                            failed.userId(), failed.message().getServerMsgId(), currentAttempt);
                    collectOfflinePushIfNeeded(
                            exhaustedOfflineEvents,
                            failed.userId(),
                            failed.message(),
                            OfflinePushTriggerReason.NODE_DELIVERY_FAILED);
                    continue;
                }
                int nextAttempt = currentAttempt + 1;
                maxNextAttempt = Math.max(maxNextAttempt, nextAttempt);
                Message retryCopy = withRetryCount(failed.message(), nextAttempt);
                byte[] bytes = ProtoMessageMapper.toProto(retryCopy).toByteArray();
                // 保持原始 DELIVERY 分区键（群聊 g:{groupId}:{memberId}，单聊会话键），避免重投跨分区乱序。
                String partitionKey = resolveDeliveryPartitionKey(failed.message(), failed.userId());
                retryPayloads.add(new KeyedMessage<>(partitionKey, bytes));
            }
            emitOfflineEvents(exhaustedOfflineEvents);
            if (retryPayloads.isEmpty()) {
                return true;
            }
            long backoffMs = computePartialRequeueBackoffMillis(maxNextAttempt);
            // 经独立守护调度器异步退避重投，既不阻塞 Kafka 消费热线程，又消除瞬时超时零退避自激放大。
            requeueBackoffScheduler.schedule(() -> {
                try {
                    if (retryPayloads.size() == 1) {
                        KeyedMessage<byte[]> single = retryPayloads.get(0);
                        queueAdapter.send(TopicNames.DELIVERY, single.key(), single.payload());
                    } else {
                        queueAdapter.sendBatch(TopicNames.DELIVERY, retryPayloads);
                    }
                } catch (RuntimeException ex) {
                    log.warn("延迟定向重投失败，count={}", retryPayloads.size(), ex);
                }
            }, backoffMs, TimeUnit.MILLISECONDS);
            return true;
        } catch (RuntimeException exception) {
            log.warn("定向重投局部失败投递事件失败，回退整批队列重试，count={}", failedDeliveries.size(), exception);
            return false;
        }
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

    private static boolean isNodeUnreachableDetail(String detail) {
        if (detail == null || detail.isBlank()) {
            return false;
        }
        return detail.endsWith(":circuit_open")
                || detail.endsWith(":channel_unavailable")
                || "circuit_open".equals(detail)
                || "channel_unavailable".equals(detail);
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

    static long computePartialRequeueBackoffMillis(int nextAttempt) {
        int shift = Math.min(Math.max(0, nextAttempt - 1), 4);
        return Math.min(PARTIAL_REQUEUE_BASE_BACKOFF_MS << shift, PARTIAL_REQUEUE_MAX_BACKOFF_MS);
    }

    private static Message withRetryCount(Message source, int nextAttempt) {
        Map<String, String> updatedAttributes = source.getAttributes() == null
                ? new HashMap<>(2)
                : new HashMap<>(source.getAttributes());
        updatedAttributes.put(ATTR_DELIVERY_RETRY_COUNT, String.valueOf(nextAttempt));
        source.setAttributes(updatedAttributes);
        return source;
    }

    private record PendingNodeRequest(
            DispatchMessageReq req,
            CompletableFuture<NodeDispatchOutcome> promise) {
    }

    private CompletableFuture<NodeDispatchOutcome> dispatchToNodeAsync(String gatewayNode, DispatchMessageReq req) {
        if (!gatewayNode.isEmpty() && gatewayPushTransport != null && gatewayPushTransport.isAvailable()) {
            long startedAt = ImMetrics.startTimer();
            CompletableFuture<GatewayPushResult> future = gatewayPushTransport instanceof AsyncGatewayPushTransport asyncTransport
                    ? asyncTransport.pushDeliveryAsync(gatewayNode, req)
                    : CompletableFuture.completedFuture(gatewayPushTransport.pushDelivery(gatewayNode, req));
            return future.thenApply(pushResult -> {
                GatewayPushResult normalized = pushResult == null
                        ? GatewayPushResult.fallback("null_result")
                        : pushResult;
                ImMetrics.directPush(metricLabel(normalized), startedAt);
                if (normalized.isDelivered()) {
                    return NodeDispatchOutcome.deliveredOutcome();
                }
                if (normalized.isRetryableFailure()) {
                    return NodeDispatchOutcome.retryable(gatewayNode + ":" + normalized.detail());
                }
                return NodeDispatchOutcome.notDelivered();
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
                    log.warn("单聊发件人在线同步路由查询失败，忽略以免影响主投递，senderId={}", senderId, exception);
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

    private record NodeDispatchOutcome(boolean delivered, boolean retryableFailure, String detail) {
        private static NodeDispatchOutcome deliveredOutcome() {
            return new NodeDispatchOutcome(true, false, null);
        }

        private static NodeDispatchOutcome retryable(String detail) {
            return new NodeDispatchOutcome(false, true, detail);
        }

        private static NodeDispatchOutcome notDelivered() {
            return new NodeDispatchOutcome(false, false, null);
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
        payload.setMsg(message);
        payload.setDeliveryId(message.getServerMsgId());
        return payload;
    }
}
