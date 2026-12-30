package com.cheeseocean.im.common.core.store.route;

/**
 * 待注销的连接路由标识。
 *
 * <p>携带已知的 {@code sessionId} 与 {@code connectionId} 围栏值，支持零 {@code HGET} 批量清理。</p>
 *
 * @author xxxcrel
 */
public record RouteUnregister(
        String userId,
        String deviceId,
        String sessionId,
        String connectionId) {
}
