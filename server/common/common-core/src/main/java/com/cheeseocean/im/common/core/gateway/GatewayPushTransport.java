package com.cheeseocean.im.common.core.gateway;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.user.KickoffCommand;

/**
 * 按 gatewayNode 直连推流端口。
 *
 * <p>在线投递优先经持久双向通道直达目标 postoffice 节点并即时返回确定结果，
 * 通道不可用或超时时调用方回退至 Redis 节点队列。</p>
 */
public interface GatewayPushTransport {

    /**
     * 向指定网关节点直推在线消息或控制通知。
     */
    GatewayPushResult pushDelivery(String gatewayNode, DispatchMessageReq req);

    /**
     * 向指定网关节点直推踢下线控制命令。
     */
    GatewayPushResult pushKickoff(String gatewayNode, KickoffCommand command);

    /**
     * 标识当前直连推流传输层是否处于启用就绪态。
     */
    boolean isAvailable();
}
