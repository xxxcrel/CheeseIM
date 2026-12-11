package com.cheeseocean.im.postman.listener;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageResp;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchPayload;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchResult;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.OfflinePushTriggerReason;
import com.cheeseocean.im.common.api.route.OnlineRouteQueryService;
import com.cheeseocean.im.common.api.rpc.OnlineDispatcher;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.gateway.GatewayPushResult;
import com.cheeseocean.im.common.core.gateway.GatewayPushTransport;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.queue.annotation.QueueListener;
import com.cheeseocean.im.common.core.push.OfflinePushEventFactory;
import com.cheeseocean.im.postman.route.DirectRedisOnlineRouteReader;
import com.cheeseocean.im.postman.sender.OfflinePushEventProducer;
import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * {@code DELIVERY} 队列消费者，负责将消息按在线路由直推至目标 postoffice 节点，离线时触发离线推送。
 */
@Component
public class DeliveryEventListener {

    private static final Logger log = CommonLoggers.POSTMAN;

    private final OnlineRouteQueryService onlineRouteQueryService;
    private final DirectRedisOnlineRouteReader directRedisOnlineRouteReader;
    private final OnlineDispatcher onlineDispatcher;
    private final OfflinePushEventProducer offlinePushProducer;
    private final GatewayPushTransport gatewayPushTransport;
    private final OfflinePushEventFactory offlinePushEventFactory;

    @Autowired
    public DeliveryEventListener(
            OnlineRouteQueryService onlineRouteQueryService,
            ObjectProvider<DirectRedisOnlineRouteReader> directRouteReaderProvider,
            OnlineDispatcher onlineDispatcher,
            OfflinePushEventProducer offlinePushProducer,
            ObjectProvider<GatewayPushTransport> gatewayPushTransportProvider,
            OfflinePushEventFactory offlinePushEventFactory) {
        this.onlineRouteQueryService = onlineRouteQueryService;
        this.directRedisOnlineRouteReader = directRouteReaderProvider.getIfAvailable();
        this.onlineDispatcher = onlineDispatcher;
        this.offlinePushProducer = offlinePushProducer;
        this.gatewayPushTransport = gatewayPushTransportProvider.getIfAvailable();
        this.offlinePushEventFactory = offlinePushEventFactory;
    }

    /**
     * 轻量测试与不装配直连推流器的嵌入场景构造入口。
     */
    DeliveryEventListener(
            OnlineRouteQueryService onlineRouteQueryService,
            OnlineDispatcher onlineDispatcher,
            OfflinePushEventProducer offlinePushProducer) {
        this.onlineRouteQueryService = onlineRouteQueryService;
        this.directRedisOnlineRouteReader = null;
        this.onlineDispatcher = onlineDispatcher;
        this.offlinePushProducer = offlinePushProducer;
        this.gatewayPushTransport = null;
        this.offlinePushEventFactory = new OfflinePushEventFactory();
    }

    @QueueListener(topic = TopicNames.DELIVERY, group = "push-delivery")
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
        for (String userId : resolveTargets(message)) {
            deliverToUser(userId, message);
        }
        if (shouldSyncSenderOnline(message)) {
            syncSenderOnline(message.getSenderId(), message);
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

    /**
     * 单聊发件人在线同步：向发件人当前在线设备直推带正式 {@code seq} 的权威消息副本，
     * 供发件端即时回填 {@code seq} 与多端同步；发件人离线不触发离线推送，瞬态失败不阻塞主投递。
     */
    private void syncSenderOnline(String senderId, Message message) {
        try {
            List<RouteSnapshot> routes = findUserRoutes(senderId);
            if (routes == null || routes.isEmpty()) {
                return;
            }
            Map<String, List<RouteSnapshot>> routesByNode = groupRoutesByNode(routes);
            for (Map.Entry<String, List<RouteSnapshot>> entry : routesByNode.entrySet()) {
                dispatchToNode(entry.getKey(), buildDispatchReq(senderId, entry.getValue(), message));
            }
        } catch (RuntimeException exception) {
            log.warn("单聊发件人在线同步失败，忽略以免影响主投递，serverMsgId={}, senderId={}",
                    message.getServerMsgId(), senderId, exception);
        }
    }

    private List<String> resolveTargets(Message message) {
        // 写扩散群消息已在 postmaster 端拆解为 per-member DeliveryEvent（chatType=GROUP, receiverId=memberId）；
        // 读扩散群消息（SUPER_GROUP）不进入 DELIVERY 队列。
        if (message.getReceiverId() == null || message.getReceiverId().isBlank()) {
            return List.of();
        }
        return List.of(message.getReceiverId());
    }

    /**
     * 按 gatewayNode 分组直推至目标 postoffice 节点。
     *
     * <p>任一节点返回 {@code DELIVERED} 即完成在线投递；全部节点确定性失联（{@code NO_CONN / UNWRITABLE}
     * 或节点 endpoint 已过期注销）则立即发布 {@code OFFLINE_PUSH}；若无节点送达且存在可重试瞬态故障
     * （超时、背压、断路器打开或 {@code WRITE_PENDING}），抛出异常交由队列重试。</p>
     */
    private void deliverToUser(String userId, Message message) {
        List<RouteSnapshot> routes = findUserRoutes(userId);
        if (routes == null || routes.isEmpty()) {
            emitOfflinePushIfNeeded(userId, message, OfflinePushTriggerReason.ROUTE_ABSENT);
            return;
        }

        Map<String, List<RouteSnapshot>> routesByNode = groupRoutesByNode(routes);

        boolean anyDelivered = false;
        boolean anyRetryableFailure = false;
        String retryFailureDetail = null;

        for (Map.Entry<String, List<RouteSnapshot>> entry : routesByNode.entrySet()) {
            String gatewayNode = entry.getKey();
            DispatchMessageReq req = buildDispatchReq(userId, entry.getValue(), message);
            NodeDispatchOutcome outcome = dispatchToNode(gatewayNode, req);
            if (outcome.delivered()) {
                anyDelivered = true;
            } else if (outcome.retryableFailure()) {
                anyRetryableFailure = true;
                retryFailureDetail = outcome.detail();
            }
        }

        if (anyDelivered) {
            return;
        }
        if (anyRetryableFailure) {
            throw new IllegalStateException("Direct gateway push retryable failure: " + retryFailureDetail);
        }
        emitOfflinePushIfNeeded(userId, message, OfflinePushTriggerReason.NODE_DELIVERY_FAILED);
    }

    private Map<String, List<RouteSnapshot>> groupRoutesByNode(List<RouteSnapshot> routes) {
        return routes.stream()
                .collect(Collectors.groupingBy(r ->
                        r.getGatewayNode() != null && !r.getGatewayNode().isBlank()
                                ? r.getGatewayNode() : ""));
    }

    private NodeDispatchOutcome dispatchToNode(String gatewayNode, DispatchMessageReq req) {
        if (!gatewayNode.isEmpty() && gatewayPushTransport != null && gatewayPushTransport.isAvailable()) {
            long startedAt = ImMetrics.startTimer();
            GatewayPushResult pushResult = gatewayPushTransport.pushDelivery(gatewayNode, req);
            if (pushResult == null) {
                pushResult = GatewayPushResult.fallback("null_result");
            }
            ImMetrics.directPush(metricLabel(pushResult), startedAt);
            if (pushResult.isDelivered()) {
                return NodeDispatchOutcome.deliveredOutcome();
            }
            if (pushResult.isRetryableFailure()) {
                return NodeDispatchOutcome.retryable(gatewayNode + ":" + pushResult.detail());
            }
            return NodeDispatchOutcome.notDelivered();
        }
        // 降级：gatewayNode 为空的历史数据或显式禁用直连推流时，直调 Dubbo OnlineDispatcher
        DispatchMessageResp resp = onlineDispatcher.dispatchMessage(req);
        return hasSuccessfulDispatch(resp)
                ? NodeDispatchOutcome.deliveredOutcome()
                : NodeDispatchOutcome.notDelivered();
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

    private List<RouteSnapshot> findUserRoutes(String userId) {
        if (directRedisOnlineRouteReader != null) {
            return directRedisOnlineRouteReader.findByUser(userId);
        }
        return onlineRouteQueryService.findByUser(userId);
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

    private void emitOfflinePushIfNeeded(
            String userId,
            Message message,
            OfflinePushTriggerReason reason) {
        if (!needsOfflinePush(message)) {
            return;
        }
        offlinePushProducer.publish(userId, offlinePushEventFactory.create(userId, message, reason));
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
