package com.cheeseocean.im.postdesk.filter;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.postdesk.exception.HttpErrorMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.Collections;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 基于 Redis 单脚本固定窗口的跨副本限流器。
 *
 * <p>封装固定窗口 INCR+PEXPIRE、Redis 故障短熔断 fail-open 恢复探测、429 响应输出及
 * SHA-256 指纹计算，供 IP 边缘过滤器和用户维度拦截器共用。</p>
 *
 * @author xxxcrel
 */
public class RedisFixedWindowRateLimiter {

    private static final DefaultRedisScript<Long> INCREMENT_SCRIPT =
            new DefaultRedisScript<>("""
                    local current = redis.call('INCR', KEYS[1])
                    if current == 1 then
                        redis.call('PEXPIRE', KEYS[1], ARGV[1])
                    end
                    return current
                    """, Long.class);

    private final StringRedisTemplate redisTemplate;
    private final Clock clock;
    private final long windowMillis;
    private final long failOpenRetryMillis;
    private final String metricPrefix;
    private final AtomicLong redisUnavailableUntil = new AtomicLong();
    private final AtomicBoolean recoveryProbeInProgress = new AtomicBoolean();

    /**
     * 创建独立熔断状态的固定窗口限流器；{@code redisTemplate} 为空时直接放行，窗口与熔断参数自动夹紧。
     */
    public RedisFixedWindowRateLimiter(
            StringRedisTemplate redisTemplate,
            Clock clock,
            long windowSeconds,
            long failOpenRetryMillis,
            String metricPrefix) {
        this.redisTemplate = redisTemplate;
        this.clock = clock;
        this.windowMillis = Math.min(86_400L, Math.max(1L, windowSeconds)) * 1_000L;
        this.failOpenRetryMillis = Math.min(60_000L, Math.max(100L, failOpenRetryMillis));
        this.metricPrefix = metricPrefix == null ? "" : metricPrefix;
    }

    public long nowMillis() {
        return clock.millis();
    }

    public long windowBucket(long nowMillis) {
        return nowMillis / windowMillis;
    }

    /**
     * 判断本次请求是否允许通过；Redis 不可用时按 fail-open 放行并记录 unavailable 指标。
     */
    public boolean allow(String key, long limit, long nowMillis) {
        if (redisTemplate == null) {
            return true;
        }
        long unavailableUntil = redisUnavailableUntil.get();
        if (nowMillis < unavailableUntil) {
            ImMetrics.apiRateLimit(metricPrefix + "unavailable");
            return true;
        }
        boolean recoveryProbe = unavailableUntil > 0L;
        if (recoveryProbe && !recoveryProbeInProgress.compareAndSet(false, true)) {
            ImMetrics.apiRateLimit(metricPrefix + "unavailable");
            return true;
        }
        Long current;
        try {
            current = redisTemplate.execute(
                    INCREMENT_SCRIPT,
                    Collections.singletonList(key),
                    Long.toString(windowMillis + 1_000L));
        } catch (RuntimeException redisUnavailable) {
            markUnavailable(nowMillis);
            return true;
        } finally {
            if (recoveryProbe) {
                recoveryProbeInProgress.set(false);
            }
        }
        if (current == null) {
            markUnavailable(nowMillis);
            return true;
        }
        redisUnavailableUntil.set(0L);
        if (current <= limit) {
            ImMetrics.apiRateLimit(metricPrefix + "allowed");
            return true;
        }
        ImMetrics.apiRateLimit(metricPrefix + "rejected");
        return false;
    }

    /**
     * 输出标准 429 限流响应及 Retry-After 响应头。
     */
    public void writeTooManyRequests(HttpServletResponse response, long nowMillis) throws IOException {
        writeTooManyRequests(null, response, nowMillis);
    }

    /**
     * 共用 HTTP 错误映射输出标准 429 限流响应、{@code Retry-After} 与请求关联 ID。
     */
    public void writeTooManyRequests(
            HttpServletRequest request,
            HttpServletResponse response,
            long nowMillis) throws IOException {
        long remainingMillis = windowMillis - Math.floorMod(nowMillis, windowMillis);
        long retryAfterSeconds = Math.max(1L, (remainingMillis + 999L) / 1_000L);
        response.setHeader("Retry-After", Long.toString(retryAfterSeconds));
        HttpErrorMapper.writeJsonResponse(request, response, ErrorCode.RATE_LIMITED);
    }

    /**
     * 计算字符串的 SHA-256 十六进制摘要，用于隔离原始 IP 或幂等键。
     */
    public static String sha256Hex(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256")
                            .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 不可用", impossible);
        }
    }

    private void markUnavailable(long nowMillis) {
        redisUnavailableUntil.accumulateAndGet(nowMillis + failOpenRetryMillis, Math::max);
        ImMetrics.apiRateLimit(metricPrefix + "unavailable");
    }
}
