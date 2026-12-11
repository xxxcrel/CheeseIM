package com.cheeseocean.im.common.core.store.login;

/**
 * 全局登录 lease 的类型化视图。
 *
 * @author xxxcrel
 */
public record LoginLease(
        String tenantId,
        String userId,
        String connectionId,
        long generation,
        String gatewayNode,
        String deviceId,
        Integer platformId,
        String platformClass,
        String sessionId,
        long expireAt) {
}
