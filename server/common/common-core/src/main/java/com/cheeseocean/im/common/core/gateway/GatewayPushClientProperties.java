package com.cheeseocean.im.common.core.gateway;

import com.cheeseocean.im.common.api.enums.RuntimeConfigGroupEnum;
import com.cheeseocean.im.common.core.ops.RuntimeTunable;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 网关直连推流客户端配置，供 postmaster 在线投递与 postoffice 跨节点踢线共用。
 *
 * @author xxxcrel
 */
@Data
@ConfigurationProperties(prefix = "cheeseim.direct-push.client")
public class GatewayPushClientProperties {

    /** 是否启用网关内网直连推流客户端。 */
    private boolean enabled = true;
    /** 与网关推流服务端约定的鉴权令牌。 */
    private String authToken = "";
    /** Netty 客户端事件循环 I/O 线程数（下限为 1）。 */
    private int ioThreads = Math.max(2, Runtime.getRuntime().availableProcessors());
    /** 每个网关节点维持的并发连接数（有效范围 1~32）。 */
    private int channelsPerNode = 4;
    /** 单次直推请求等待网关响应的超时时间（毫秒，下限 20ms）。 */
    @RuntimeTunable(
            group = RuntimeConfigGroupEnum.RATE_LIMIT_AND_CACHE,
            description = "网关 :5149 内网直连推流请求超时（毫秒）",
            min = 50,
            max = 5_000)
    private volatile long requestTimeoutMs = 500L;
    /** 建立网关直连 TCP 连接的超时时间（毫秒，下限 100ms）。 */
    private int connectTimeoutMs = 500;
    /** 单帧协议报文允许的最大字节数（下限 64KiB）。 */
    private int maxFrameBytes = 4 * 1024 * 1024;
    /** 单网关节点允许的最大在途请求并发上限。 */
    private int maxInFlightPerNode = 16_384;
    /** 单次批量投递帧最多打包的消息条数（有效范围 1~256）。 */
    private int maxBatchFrameItems = 64;
    /** 网关节点地址解析结果缓存有效期（毫秒，下限 1000ms）。 */
    private long endpointCacheTtlMs = 10_000L;

    /** 连续传输失败触发单节点熔断的次数阈值。 */
    @RuntimeTunable(
            group = RuntimeConfigGroupEnum.RATE_LIMIT_AND_CACHE,
            description = "网关直推单节点熔断器连续失败触发阈值",
            min = 3,
            max = 200)
    private volatile int circuitBreakerFailureThreshold = 20;
    /** 连续请求超时触发单节点熔断的次数阈值（不低于失败熔断阈值）。 */
    private int timeoutCircuitBreakerFailureThreshold = 40;

    /** 熔断打开后进入半开探活前的冷却时长（毫秒，下限 1000ms）。 */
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
        return Math.max(1, maxInFlightPerNode);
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
