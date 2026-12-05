package com.cheeseocean.im.common.core.gateway;

import com.cheeseocean.im.common.api.enums.GatewayPushStatus;

/**
 * 网关直连推流执行结果。
 *
 * <p>{@code transportReachable == false} 或非确定性失败表示应回退节点队列路径。</p>
 */
public record GatewayPushResult(
        GatewayPushStatus status,
        boolean transportReachable,
        String detail) {

    public static GatewayPushResult delivered() {
        return new GatewayPushResult(GatewayPushStatus.DELIVERED, true, "OK");
    }

    public static GatewayPushResult noConn() {
        return new GatewayPushResult(GatewayPushStatus.NO_CONN, true, "CONNECTION_NOT_FOUND");
    }

    public static GatewayPushResult unwritable(String detail) {
        return new GatewayPushResult(GatewayPushStatus.UNWRITABLE, true, detail);
    }

    public static GatewayPushResult rejected(String detail) {
        return new GatewayPushResult(GatewayPushStatus.REJECTED, true, detail);
    }

    public static GatewayPushResult failed(String detail) {
        return new GatewayPushResult(GatewayPushStatus.FAILED, true, detail);
    }

    public static GatewayPushResult fallback(String reason) {
        return new GatewayPushResult(GatewayPushStatus.FAILED, false, reason);
    }

    public boolean isDelivered() {
        return transportReachable && status == GatewayPushStatus.DELIVERED;
    }

    public boolean isTerminalMiss() {
        return transportReachable
                && (status == GatewayPushStatus.NO_CONN || status == GatewayPushStatus.UNWRITABLE);
    }

    public boolean shouldFallbackToQueue() {
        return !transportReachable
                || status == GatewayPushStatus.FAILED
                || status == GatewayPushStatus.REJECTED;
    }
}
