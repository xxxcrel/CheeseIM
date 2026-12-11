package com.cheeseocean.im.postbox.listener;

import com.cheeseocean.im.common.api.dto.push.PushResult;
import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.enums.OfflinePushTriggerReason;
import com.cheeseocean.im.common.api.event.OfflinePushEvent;
import com.cheeseocean.im.common.api.protocol.ProtoOfflinePushEventMapper;
import com.cheeseocean.im.common.api.route.OnlineRouteQueryService;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.queue.annotation.QueueListener;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import com.cheeseocean.im.postbox.service.impl.MessagePushServiceImpl;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;

/**
 * {@code OFFLINE_PUSH} 队列消费者，归属独立离线信箱服务 {@code postbox}。
 *
 * <p>执行在线复检与厂商离线推送；仅对成功或业务抑制结果正常返回，
 * 可重试失败、模糊结果与最终失败均显式抛出交由队列重试或转入 DLT。</p>
 *
 * @author xxxcrel
 */
@Component
public class OfflinePushEventListener {

    private final MessagePushServiceImpl messagePushService;
    private final OnlineRouteService onlineRouteService;

    @DubboReference(check = false)
    private OnlineRouteQueryService onlineRouteQueryService;

    @Autowired
    public OfflinePushEventListener(
            MessagePushServiceImpl messagePushService,
            ObjectProvider<OnlineRouteService> onlineRouteServiceProvider) {
        this.messagePushService = messagePushService;
        this.onlineRouteService = onlineRouteServiceProvider.getIfAvailable();
    }

    public OfflinePushEventListener(MessagePushServiceImpl messagePushService) {
        this.messagePushService = messagePushService;
        this.onlineRouteService = null;
    }

    @QueueListener(topic = TopicNames.OFFLINE_PUSH, group = "push-offline")
    public void onMessage(byte[] payload) {
        try {
            handle(ProtoOfflinePushEventMapper.parse(payload));
        } catch (IOException exception) {
            // 交给 QueueAdapter 的有限重试 + DLT，避免毒消息被日志吞掉后直接提交 offset。
            throw new IllegalArgumentException("Malformed offline push protobuf payload", exception);
        }
    }

    void handle(OfflinePushEvent event) {
        boolean nodeFailureCompensation = event.getTriggerReason() == OfflinePushTriggerReason.NODE_DELIVERY_FAILED;
        if (!nodeFailureCompensation && !findUserRoutes(event.getUserId()).isEmpty()) {
            return;
        }
        // 触发原因只服务于内部消费决策，不下发给厂商或客户端。
        event.setTriggerReason(null);
        PushResult result = messagePushService.pushOffline(event);
        if (result == null || result.isSuccess() || result.isSuppressed()) {
            return;
        }
        throw new OfflinePushDeliveryException(
                result.getOutcome(),
                "Offline push did not succeed: outcome=" + result.getOutcome().getCode()
                        + ", userId=" + event.getUserId()
                        + ", serverMsgId=" + event.getServerMsgId()
                        + ", reason=" + result.getTraceId());
    }

    private List<RouteSnapshot> findUserRoutes(String userId) {
        if (onlineRouteService != null) {
            return onlineRouteService.findByUser(userId);
        }
        if (onlineRouteQueryService != null) {
            return onlineRouteQueryService.findByUser(userId);
        }
        return List.of();
    }
}
