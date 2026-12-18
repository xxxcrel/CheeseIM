package com.cheeseocean.im.postdesk.filter;

import com.cheeseocean.im.common.api.enums.RuntimeConfigGroupEnum;
import com.cheeseocean.im.common.core.ops.RuntimeTunable;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * HTTP API 两级固定窗口限流运行时配置（绑定 {@code cheeseim.api.rate-limit.*}）。
 *
 * @author xxxcrel
 */
@Data
@Component
@ConfigurationProperties(prefix = "cheeseim.api.rate-limit")
public class ApiRateLimitProperties {

    @RuntimeTunable(
            group = RuntimeConfigGroupEnum.RATE_LIMIT_AND_CACHE,
            description = "HTTP API 边缘固定窗口限流总开关",
            confirmRequired = true)
    private volatile boolean enabled = true;

    @RuntimeTunable(
            group = RuntimeConfigGroupEnum.RATE_LIMIT_AND_CACHE,
            description = "未认证匿名 IP 单窗口最大请求数",
            min = 10,
            max = 100_000)
    private volatile long requestsPerWindow = 120L;

    @RuntimeTunable(
            group = RuntimeConfigGroupEnum.RATE_LIMIT_AND_CACHE,
            description = "已认证共享出口 IP（企业 NAT）单窗口最大请求数",
            min = 60,
            max = 1_000_000)
    private volatile long authenticatedIpRequestsPerWindow = 1_200L;

    @RuntimeTunable(
            group = RuntimeConfigGroupEnum.RATE_LIMIT_AND_CACHE,
            description = "单用户维度单窗口最大请求数",
            min = 10,
            max = 100_000)
    private volatile long userRequestsPerWindow = 120L;

    private long windowSeconds = 60L;
    private int trustedProxyHops = 0;
    private long failOpenRetryMillis = 1_000L;
}
