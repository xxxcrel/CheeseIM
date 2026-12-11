package com.cheeseocean.im.common.core.store.route;

/**
 * 待持久化的连接路由心跳。
 *
 * @author xxxcrel
 */
public record RouteHeartbeat(
        String userId,
        String deviceId,
        String sessionId,
        String connectionId,
        long heartbeatAt) {
}
