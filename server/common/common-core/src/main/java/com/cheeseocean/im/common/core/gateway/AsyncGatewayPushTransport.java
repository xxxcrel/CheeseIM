package com.cheeseocean.im.common.core.gateway;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;

import java.util.concurrent.CompletableFuture;

/**
 * 异步网关直连推流扩展端口。
 *
 * <p>由支持单连接多路复用并发派发的客户端实现（如 {@link NettyGatewayPushTransport}），
 * 供批量投递消费者一次性发出整批推流请求再统一收敛结果。</p>
 *
 * @author xxxcrel
 */
public interface AsyncGatewayPushTransport extends GatewayPushTransport {

    /**
     * 异步向指定网关节点直推在线消息，返回始终以确定 {@link GatewayPushResult} 完成的 Future。
     */
    CompletableFuture<GatewayPushResult> pushDeliveryAsync(String gatewayNode, DispatchMessageReq req);
}
