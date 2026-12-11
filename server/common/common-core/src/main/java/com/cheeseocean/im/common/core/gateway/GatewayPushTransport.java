package com.cheeseocean.im.common.core.gateway;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.user.KickoffCommand;

/**
 * 按 gatewayNode 直连推流端口。
 *
 * <p>在线投递与跨节点踢线经持久多路复用 TCP 通道直达目标 postoffice 节点并即时返回确定结果；
 * 通道不可用或超时时返回 fallback 分类交由调用方重试或降级。</p>
 *
 * @author xxxcrel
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
