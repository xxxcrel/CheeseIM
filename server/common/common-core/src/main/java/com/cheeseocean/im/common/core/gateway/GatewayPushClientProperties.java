package com.cheeseocean.im.common.core.gateway;

import com.cheeseocean.im.common.api.enums.RuntimeConfigGroupEnum;
import com.cheeseocean.im.common.core.ops.RuntimeTunable;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 网关直连推流客户端配置，供 postman 在线投递与 postoffice 跨节点踢线共用。
 *
 * @author xxxcrel
 */
@Data
@ConfigurationProperties(prefix = "cheeseim.direct-push.client")
public class GatewayPushClientProperties {

    private boolean enabled = true;
    private String authToken = "";
    private int ioThreads = Math.max(2, Runtime.getRuntime().availableProcessors());
    private int channelsPerNode = 4;
    @RuntimeTunable(
            group = RuntimeConfigGroupEnum.RATE_LIMIT_AND_CACHE,
            description = "网关 :5149 内网直连推流请求超时（毫秒）",
            min = 50,
            max = 5_000)
    private volatile long requestTimeoutMs = 500L;
    private int connectTimeoutMs = 500;
    private int maxFrameBytes = 4 * 1024 * 1024;
    private int maxInFlightPerNode = 16_384;
    private int maxBatchFrameItems = 64;
    private long endpointCacheTtlMs = 10_000L;

    @RuntimeTunable(
            group = RuntimeConfigGroupEnum.RATE_LIMIT_AND_CACHE,
            description = "网关直推单节点熔断器连续失败触发阈值",
            min = 3,
            max = 200)
    private volatile int circuitBreakerFailureThreshold = 20;
    private int timeoutCircuitBreakerFailureThreshold = 40;

    @RuntimeTunable(
            group = RuntimeConfigGroupEnum.RATE_LIMIT_AND_CACHE,
            description = "网关直推单节点熔断器半开恢复等待（毫秒）",
            min = 1_000,
            max = 30_000)
    private volatile long circuitBreakerOpenMs = 2_000L;

    public int getIoThreads() {
        return Math.max(1, ioThreads);
    }

    public int getChannelsPerNode() {
        return Math.min(32, Math.max(1, channelsPerNode));
    }

    public long getRequestTimeoutMs() {
        return Math.max(20L, requestTimeoutMs);
    }

    public int getConnectTimeoutMs() {
        return Math.max(100, connectTimeoutMs);
    }

    public int getMaxFrameBytes() {
        return Math.max(64 * 1024, maxFrameBytes);
    }

    public int getMaxInFlightPerNode() {
        return Math.max(64, maxInFlightPerNode);
    }

    public int getMaxBatchFrameItems() {
        return Math.min(256, Math.max(1, maxBatchFrameItems));
    }

    public long getEndpointCacheTtlMs() {
        return Math.max(1_000L, endpointCacheTtlMs);
    }

    public int getCircuitBreakerFailureThreshold() {
        return Math.max(1, circuitBreakerFailureThreshold);
    }

    public int getTimeoutCircuitBreakerFailureThreshold() {
        return Math.max(getCircuitBreakerFailureThreshold(), timeoutCircuitBreakerFailureThreshold);
    }

    public long getCircuitBreakerOpenMs() {
        return Math.max(1_000L, circuitBreakerOpenMs);
    }
}
