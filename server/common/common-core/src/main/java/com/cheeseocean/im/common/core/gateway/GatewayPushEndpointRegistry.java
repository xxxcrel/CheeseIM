package com.cheeseocean.im.common.core.gateway;

import java.time.Duration;

/**
 * 网关直连推流端点注册与发现端口，屏蔽具体状态存储实现（如 Redis）。
 *
 * @author xxxcrel
 */
public interface GatewayPushEndpointRegistry {

    /**
     * 注册或续期当前网关节点的直连推流地址（{@code host:port}）。
     */
    void register(String nodeId, String endpoint, Duration ttl);

    /**
     * 按节点 ID 查询当前有效的直连推流地址；未注册或已过期返回 {@code null}。
     */
    String lookup(String nodeId);

    /**
     * 仅当当前存储的地址与 {@code expectedEndpoint} 一致时注销，避免误删新实例注册的地址。
     */
    void unregisterIfMatches(String nodeId, String expectedEndpoint);
}
