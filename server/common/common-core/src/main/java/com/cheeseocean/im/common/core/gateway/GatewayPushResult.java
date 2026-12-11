package com.cheeseocean.im.common.core.gateway;

import com.cheeseocean.im.common.api.enums.GatewayPushStatus;

/**
 * 网关直连推流执行结果。
 *
 * <p>{@code DELIVERED} 表示网关节点已确认送达；{@code NO_CONN / UNWRITABLE} 与 {@code endpoint_missing}
 * 表示目标连接或节点不可达，应直接触发离线推送；其余瞬态故障应交由上游队列重试。</p>
 *
 * @author xxxcrel
 */
public record GatewayPushResult(
        GatewayPushStatus status,
        boolean transportReachable,
        String detail) {

    public static final String DETAIL_ENDPOINT_MISSING = "endpoint_missing";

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

    public boolean isEndpointMissing() {
        return !transportReachable && DETAIL_ENDPOINT_MISSING.equals(detail);
    }

    public boolean isRetryableFailure() {
        return !isDelivered() && !isTerminalMiss() && !isEndpointMissing();
    }
}
