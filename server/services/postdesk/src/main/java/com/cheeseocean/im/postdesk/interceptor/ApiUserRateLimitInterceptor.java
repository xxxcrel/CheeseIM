package com.cheeseocean.im.postdesk.interceptor;

import com.cheeseocean.im.postdesk.auth.AccessTokenSessionResolver;
import com.cheeseocean.im.postdesk.filter.ApiRateLimitProperties;
import com.cheeseocean.im.postdesk.filter.RedisFixedWindowRateLimiter;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.core.constants.RedisKeys;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jspecify.annotations.NonNull;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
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
    private final ApiRateLimitProperties properties;

    @Autowired
    public ApiUserRateLimitInterceptor(
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            ApiRateLimitProperties properties) {
        this(redisTemplateProvider.getIfAvailable(), Clock.systemUTC(), properties);
    }

    ApiUserRateLimitInterceptor(
            StringRedisTemplate redisTemplate,
            Clock clock,
            boolean enabled,
            long userRequestsPerWindow,
            long windowSeconds,
            long failOpenRetryMillis) {
        ApiRateLimitProperties props = new ApiRateLimitProperties();
        props.setEnabled(enabled);
        props.setUserRequestsPerWindow(userRequestsPerWindow);
        props.setWindowSeconds(windowSeconds);
        props.setFailOpenRetryMillis(failOpenRetryMillis);
        this.rateLimiter = new RedisFixedWindowRateLimiter(
                redisTemplate, clock, windowSeconds, failOpenRetryMillis, "user_");
        this.properties = props;
    }

    private ApiUserRateLimitInterceptor(
            StringRedisTemplate redisTemplate,
            Clock clock,
            ApiRateLimitProperties properties) {
        this.rateLimiter = new RedisFixedWindowRateLimiter(
                redisTemplate,
                clock,
                properties.getWindowSeconds(),
                properties.getFailOpenRetryMillis(),
                "user_");
        this.properties = properties;
    }

    @Override
    public boolean preHandle(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull Object handler) throws IOException {
        if (!properties.isEnabled()) {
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
        long limit = Math.min(1_000_000_000L, Math.max(1L, properties.getUserRequestsPerWindow()));
        if (rateLimiter.allow(key, limit, now)) {
            return true;
        }
        rateLimiter.writeTooManyRequests(response, now);
        return false;
    }
}
