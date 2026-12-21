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
        GatewayPushFailureReason failureReason,
        String detail) {

    public static final String DETAIL_ENDPOINT_MISSING = GatewayPushFailureReason.ENDPOINT_MISSING.getCode();

    public GatewayPushResult {
        failureReason = failureReason != null
                ? failureReason
                : inferFailureReason(status, transportReachable);
    }

    public static GatewayPushResult delivered() {
        return new GatewayPushResult(GatewayPushStatus.DELIVERED, true, GatewayPushFailureReason.NONE, "OK");
    }

    public static GatewayPushResult noConn() {
        return new GatewayPushResult(GatewayPushStatus.NO_CONN, true, GatewayPushFailureReason.NONE, "CONNECTION_NOT_FOUND");
    }

    public static GatewayPushResult unwritable(String detail) {
        return new GatewayPushResult(GatewayPushStatus.UNWRITABLE, true, GatewayPushFailureReason.NONE, detail);
    }

    public static GatewayPushResult rejected(String detail) {
        return new GatewayPushResult(GatewayPushStatus.REJECTED, true, GatewayPushFailureReason.REMOTE_REJECTED, detail);
    }

    public static GatewayPushResult failed(String detail) {
        return new GatewayPushResult(GatewayPushStatus.FAILED, true, GatewayPushFailureReason.REMOTE_FAILED, detail);
    }

    public static GatewayPushResult fallback(GatewayPushFailureReason reason) {
        GatewayPushFailureReason resolved = reason == null ? GatewayPushFailureReason.TRANSPORT_ERROR : reason;
        return new GatewayPushResult(GatewayPushStatus.FAILED, false, resolved, resolved.getCode());
    }

    public static GatewayPushResult fallback(GatewayPushFailureReason reason, String detail) {
        GatewayPushFailureReason resolved = reason == null ? GatewayPushFailureReason.TRANSPORT_ERROR : reason;
        String resolvedDetail = (detail == null || detail.isBlank()) ? resolved.getCode() : detail;
        return new GatewayPushResult(GatewayPushStatus.FAILED, false, resolved, resolvedDetail);
    }

    public boolean isDelivered() {
        return transportReachable && status == GatewayPushStatus.DELIVERED;
    }

    public boolean isTerminalMiss() {
        return transportReachable
                && (status == GatewayPushStatus.NO_CONN || status == GatewayPushStatus.UNWRITABLE);
    }

    public boolean isEndpointMissing() {
        return !transportReachable && failureReason == GatewayPushFailureReason.ENDPOINT_MISSING;
    }

    public boolean isRetryableFailure() {
        return !isDelivered() && !isTerminalMiss() && !isEndpointMissing();
    }

    private static GatewayPushFailureReason inferFailureReason(
            GatewayPushStatus status,
            boolean transportReachable) {
        if (!transportReachable) {
            return GatewayPushFailureReason.TRANSPORT_ERROR;
        }
        if (status == null || status == GatewayPushStatus.DELIVERED
                || status == GatewayPushStatus.NO_CONN
                || status == GatewayPushStatus.UNWRITABLE) {
            return GatewayPushFailureReason.NONE;
        }
        return status == GatewayPushStatus.REJECTED
                ? GatewayPushFailureReason.REMOTE_REJECTED
                : GatewayPushFailureReason.REMOTE_FAILED;
    }
}
