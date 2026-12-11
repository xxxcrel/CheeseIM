package com.cheeseocean.im.apiserver.interceptor;

import com.cheeseocean.im.apiserver.auth.AccessTokenSessionResolver;
import com.cheeseocean.im.apiserver.filter.RedisFixedWindowRateLimiter;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.core.constants.RedisKeys;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jspecify.annotations.NonNull;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;
import java.time.Clock;

/**
 * 已认证 HTTP 请求按 userId 维度固定窗口限流。
 *
 * <p>位于 {@code ApiAuthenticationInterceptor} 之后，直接复用请求上下文内已解析的 {@code SessionPrincipal}，
 * 避免 CGNAT 出口同 IP 下多用户互相触发边缘限流。</p>
 *
 * @author xxxcrel
 */
@Component
public class ApiUserRateLimitInterceptor implements HandlerInterceptor {

    private final RedisFixedWindowRateLimiter rateLimiter;
    private final boolean enabled;
    private final long userRequestsPerWindow;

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
        this.rateLimiter = new RedisFixedWindowRateLimiter(
                redisTemplate, clock, windowSeconds, failOpenRetryMillis, "user_");
        this.enabled = enabled;
        this.userRequestsPerWindow = Math.min(1_000_000_000L, Math.max(1L, userRequestsPerWindow));
    }

    @Override
    public boolean preHandle(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull Object handler) throws IOException {
        if (!enabled) {
            return true;
        }
        Object attr = request.getAttribute(AccessTokenSessionResolver.REQUEST_PRINCIPAL_ATTRIBUTE);
        if (!(attr instanceof SessionPrincipal principal)
                || principal.getUserId() == null
                || principal.getUserId().isBlank()) {
            return true;
        }

        long now = rateLimiter.nowMillis();
        String key = RedisKeys.apiUserRateLimit(principal.getUserId(), rateLimiter.windowBucket(now));
        if (rateLimiter.allow(key, userRequestsPerWindow, now)) {
            return true;
        }
        rateLimiter.writeTooManyRequests(response, now);
        return false;
    }
}
