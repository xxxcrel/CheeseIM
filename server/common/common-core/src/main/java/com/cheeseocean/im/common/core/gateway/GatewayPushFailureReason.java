package com.cheeseocean.im.common.core.gateway;

/**
 * 网关直连推流失败原因枚举。
 *
 * <p>用于替代基于错误详情字符串后缀的松散解析，统一驱动上游在途流控、退避重投、
 * 熔断等待与离线兜底策略，同时作为低基数监控标签使用。</p>
 *
 * @author xxxcrel
 */
public enum GatewayPushFailureReason {

    NONE("none", "无失败"),
    ENDPOINT_MISSING("endpoint_missing", "目标节点地址不存在"),
    CIRCUIT_OPEN("circuit_open", "目标节点断路器开启"),
    CHANNEL_UNAVAILABLE("channel_unavailable", "目标节点通道不可用"),
    INFLIGHT_LIMIT("inflight_limit", "单节点在途并发或写缓冲达到上限"),
    TIMEOUT("timeout", "直连推流等待响应超时"),
    TRANSPORT_UNAVAILABLE("transport_unavailable", "直连推流传输层不可用"),
    TRANSPORT_ERROR("transport_error", "直连推流链路传输异常"),
    EMPTY_RESPONSE("empty_response", "网关返回空响应或缺失批量项"),
    REMOTE_REJECTED("remote_rejected", "网关主动拒绝本次直推"),
    REMOTE_FAILED("remote_failed", "网关节点处理直推失败");

    private final String code;
    private final String desc;

    GatewayPushFailureReason(String code, String desc) {
        this.code = code;
        this.desc = desc;
    }

    public String getCode() {
        return code;
    }

    public String getDesc() {
        return desc;
    }

    /**
     * 是否属于下游背压类失败（触发退避而非立即判定连接消失）。
     */
    public boolean isBackpressure() {
        return this == CIRCUIT_OPEN || this == TIMEOUT || this == INFLIGHT_LIMIT;
    }

    /**
     * 是否属于目标节点不可达类失败（定向重投预算收敛为单次，超限即转离线兜底）。
     */
    public boolean isNodeUnreachable() {
        return this == CIRCUIT_OPEN || this == CHANNEL_UNAVAILABLE || this == TRANSPORT_UNAVAILABLE;
    }

    /**
     * 返回当前失败原因对应的定向重投最大次数预算。
     */
    public int maxTargetedRequeueAttempts(int defaultMaxAttempts) {
        return isNodeUnreachable() ? 1 : Math.max(1, defaultMaxAttempts);
    }

    /**
     * 按稳定编码解析失败原因；未知编码返回 {@code null}。
     */
    public static GatewayPushFailureReason fromCode(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        String normalized = code.trim();
        for (GatewayPushFailureReason value : values()) {
            if (value.code.equals(normalized)) {
                return value;
            }
        }
        return null;
    }

    /**
     * 将历史 fallback 字符串明细映射为类型化失败原因，仅用于兼容旧构造入口。
     */
    public static GatewayPushFailureReason fromFallbackDetail(String detail) {
        if (detail == null || detail.isBlank()) {
            return TRANSPORT_ERROR;
        }
        String normalized = detail.trim();
        GatewayPushFailureReason exact = fromCode(normalized);
        if (exact != null && exact != NONE) {
            return exact;
        }
        if ("missing_batch_item".equals(normalized) || "null_result".equals(normalized)) {
            return EMPTY_RESPONSE;
        }
        return TRANSPORT_ERROR;
    }
}
