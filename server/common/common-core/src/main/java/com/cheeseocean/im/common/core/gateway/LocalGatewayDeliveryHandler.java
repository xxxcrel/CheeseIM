package com.cheeseocean.im.common.core.gateway;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;

import java.util.concurrent.CompletableFuture;

/**
 * 同 JVM 网关本地投递扩展接口，供 {@code postoffice} 暴露给 {@link LocalAwareGatewayPushTransport}。
 *
 * <p>在 {@code all-in-one} 单 JVM 模式下，当目标 {@code gatewayNode} 即为本进程节点时，
 * 直接在进程内异步派发至本地连接，避免回环 TCP 序列化与误触发远程熔断；独立微服务部署时该 Bean 不存在。</p>
 *
 * @author xxxcrel
 */
public interface LocalGatewayDeliveryHandler {

    /** 返回当前进程所属网关节点标识。 */
    String localNodeId();

    /** 在进程内异步派发在线消息并返回标准 {@link GatewayPushResult}。 */
    CompletableFuture<GatewayPushResult> dispatchLocalAsync(DispatchMessageReq req);
}
