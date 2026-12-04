package com.cheeseocean.im.apiserver.interceptor;

import com.cheeseocean.im.apiserver.auth.AccessTokenSessionResolver;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 已认证 HTTP 请求按 userId 维度固定窗口限流。
 *
 * <p>位于 {@code ApiAuthenticationInterceptor} 之后，直接复用请求上下文内已解析的 {@code SessionPrincipal}，
 * 避免 CGNAT 出口同 IP 下多用户互相触发边缘限流。</p>
 */
@Component
public class ApiUserRateLimitInterceptor implements HandlerInterceptor {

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
    private final boolean enabled;
    private final long userRequestsPerWindow;
    private final long windowMillis;
    private final long failOpenRetryMillis;
    private final AtomicLong redisUnavailableUntil = new AtomicLong();
    private final AtomicBoolean recoveryProbeInProgress = new AtomicBoolean();

    @Autowired
    public ApiUserRateLimitInterceptor(
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            @Value("${cheeseim.api.rate-limit.enabled:true}") boolean enabled,
            @Value("${cheeseim.api.rate-limit.user-requests-per-window:120}") long userRequestsPerWindow,
            @Value("${cheeseim.api.rate-limit.window-seconds:60}") long windowSeconds,
            @Value("${cheeseim.api.rate-limit.fail-open-retry-millis:1000}") long failOpenRetryMillis) {
        this(redisTemplateProvider.getIfAvailable(),
                Clock.systemUTC(),
                enabled,
                userRequestsPerWindow,
                windowSeconds,
                failOpenRetryMillis);
    }

    ApiUserRateLimitInterceptor(
            StringRedisTemplate redisTemplate,
            Clock clock,
            boolean enabled,
            long userRequestsPerWindow,
            long windowSeconds,
            long failOpenRetryMillis) {
        this.redisTemplate = redisTemplate;
        this.clock = clock;
        this.enabled = enabled;
        this.userRequestsPerWindow = Math.min(1_000_000_000L, Math.max(1L, userRequestsPerWindow));
        this.windowMillis = Math.min(86_400L, Math.max(1L, windowSeconds)) * 1_000L;
        this.failOpenRetryMillis = Math.min(60_000L, Math.max(100L, failOpenRetryMillis));
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws IOException {
        if (!enabled || redisTemplate == null) {
            return true;
        }
        Object attr = request.getAttribute(AccessTokenSessionResolver.REQUEST_PRINCIPAL_ATTRIBUTE);
        if (!(attr instanceof SessionPrincipal principal)
                || principal.getUserId() == null
                || principal.getUserId().isBlank()) {
            return true;
        }

        long now = clock.millis();
        long unavailableUntil = redisUnavailableUntil.get();
        if (now < unavailableUntil) {
            ImMetrics.apiRateLimit("user_unavailable");
            return true;
        }
        boolean recoveryProbe = unavailableUntil > 0L;
        if (recoveryProbe && !recoveryProbeInProgress.compareAndSet(false, true)) {
            ImMetrics.apiRateLimit("user_unavailable");
            return true;
        }

        String key = RedisKeys.apiUserRateLimit(principal.getUserId(), now / windowMillis);
        Long current;
        try {
            current = redisTemplate.execute(
                    INCREMENT_SCRIPT,
                    Collections.singletonList(key),
                    Long.toString(windowMillis + 1_000L));
        } catch (RuntimeException exception) {
            markUnavailable(now);
            return true;
        } finally {
            if (recoveryProbe) {
                recoveryProbeInProgress.set(false);
            }
        }

        if (current == null) {
            markUnavailable(now);
            return true;
        }
        redisUnavailableUntil.set(0L);
        if (current <= userRequestsPerWindow) {
            ImMetrics.apiRateLimit("user_allowed");
            return true;
        }
        ImMetrics.apiRateLimit("user_rejected");
        writeTooManyRequests(response, now);
        return false;
    }

    private void markUnavailable(long now) {
        redisUnavailableUntil.accumulateAndGet(now + failOpenRetryMillis, Math::max);
        ImMetrics.apiRateLimit("user_unavailable");
    }

    private void writeTooManyRequests(HttpServletResponse response, long now) throws IOException {
        long remainingMillis = windowMillis - Math.floorMod(now, windowMillis);
        long retryAfterSeconds = Math.max(1L, (remainingMillis + 999L) / 1_000L);
        response.setStatus(429);
        response.setHeader("Retry-After", Long.toString(retryAfterSeconds));
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"code\":42900,\"message\":\"请求过于频繁\"}");
    }
}
