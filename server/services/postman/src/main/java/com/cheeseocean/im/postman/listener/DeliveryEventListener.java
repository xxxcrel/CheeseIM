package com.cheeseocean.im.postman.listener;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageResp;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchPayload;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchResult;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.enums.OfflinePushTriggerReason;
import com.cheeseocean.im.common.api.route.OnlineRouteQueryService;
import com.cheeseocean.im.common.api.rpc.OnlineDispatcher;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.gateway.GatewayPushResult;
import com.cheeseocean.im.common.core.gateway.GatewayPushTransport;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.queue.annotation.QueueListener;
import com.cheeseocean.im.postman.delivery.OfflinePushEventFactory;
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

        Map<String, List<RouteSnapshot>> routesByNode = routes.stream()
                .collect(Collectors.groupingBy(r ->
                        r.getGatewayNode() != null && !r.getGatewayNode().isBlank()
                                ? r.getGatewayNode() : ""));

        boolean anyDelivered = false;
        boolean anyRetryableFailure = false;
        String retryFailureDetail = null;

        for (Map.Entry<String, List<RouteSnapshot>> entry : routesByNode.entrySet()) {
            String gatewayNode = entry.getKey();
            DispatchMessageReq req = buildDispatchReq(userId, entry.getValue(), message);

            if (!gatewayNode.isEmpty() && gatewayPushTransport != null && gatewayPushTransport.isAvailable()) {
                long startedAt = ImMetrics.startTimer();
                GatewayPushResult pushResult = gatewayPushTransport.pushDelivery(gatewayNode, req);
                if (pushResult == null) {
                    pushResult = GatewayPushResult.fallback("null_result");
                }
                ImMetrics.directPush(metricLabel(pushResult), startedAt);
                if (pushResult.isDelivered()) {
                    anyDelivered = true;
                } else if (pushResult.isRetryableFailure()) {
                    anyRetryableFailure = true;
                    retryFailureDetail = gatewayNode + ":" + pushResult.detail();
                }
            } else {
                // 降级：gatewayNode 为空的历史数据或显式禁用直连推流时，直调 Dubbo OnlineDispatcher
                DispatchMessageResp resp = onlineDispatcher.dispatchMessage(req);
                anyDelivered |= hasSuccessfulDispatch(resp);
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
