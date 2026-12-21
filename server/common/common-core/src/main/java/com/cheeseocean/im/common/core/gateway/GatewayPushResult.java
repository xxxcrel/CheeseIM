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
                : inferFailureReason(status, transportReachable, detail);
    }

    /**
     * 兼容 3 参构造入口，自动按状态与明细推导类型化 {@link GatewayPushFailureReason}。
     */
    public GatewayPushResult(GatewayPushStatus status, boolean transportReachable, String detail) {
        this(status, transportReachable, inferFailureReason(status, transportReachable, detail), detail);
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

    public static GatewayPushResult fallback(String reason) {
        return new GatewayPushResult(
                GatewayPushStatus.FAILED,
                false,
                GatewayPushFailureReason.fromFallbackDetail(reason),
                reason);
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
            boolean transportReachable,
            String detail) {
        if (!transportReachable) {
            return GatewayPushFailureReason.fromFallbackDetail(detail);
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
