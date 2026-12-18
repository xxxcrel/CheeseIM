package com.cheeseocean.im.postdesk.interceptor;

import com.cheeseocean.im.postdesk.auth.AccessTokenSessionResolver;
import com.cheeseocean.im.postdesk.filter.ApiIdempotencyProperties;
import com.cheeseocean.im.postdesk.filter.RedisFixedWindowRateLimiter;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.store.idempotency.IdempotencyStore;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;
import java.time.Duration;

/**
 * 为声明当前会话主体的 HTTP 写接口提供可选的跨副本幂等占位。
 *
 * <p>只在客户端明确携带 {@code Idempotency-Key} 时生效。首次请求占位并在成功/4xx 响应后保留至 TTL 到期，
 * 同一 key 的重复请求返回 409；若服务端抛出异常或返回 5xx，则在 {@code afterCompletion} 释放占位键以便安全重试。</p>
 *
 * @author xxxcrel
 */
@Component
public class ApiIdempotencyInterceptor implements HandlerInterceptor {

    private static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    private static final String ACQUIRED_KEY_ATTRIBUTE = ApiIdempotencyInterceptor.class.getName() + ".ACQUIRED_KEY";

    private final AccessTokenSessionResolver accessTokenSessionResolver;
    private final IdempotencyStore idempotencyStore;
    private final ApiIdempotencyProperties properties;

    @Autowired
    public ApiIdempotencyInterceptor(
            AccessTokenSessionResolver accessTokenSessionResolver,
            IdempotencyStore idempotencyStore,
            ApiIdempotencyProperties properties) {
        this.accessTokenSessionResolver = accessTokenSessionResolver;
        this.idempotencyStore = idempotencyStore;
        this.properties = properties;
    }

    ApiIdempotencyInterceptor(
            AccessTokenSessionResolver accessTokenSessionResolver,
            IdempotencyStore idempotencyStore,
            boolean enabled,
            long ttlSeconds) {
        ApiIdempotencyProperties props = new ApiIdempotencyProperties();
        props.setEnabled(enabled);
        props.setTtlSeconds(ttlSeconds);
        this.accessTokenSessionResolver = accessTokenSessionResolver;
        this.idempotencyStore = idempotencyStore;
        this.properties = props;
    }

    @Override
    public boolean preHandle(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull Object handler)
            throws IOException {
        if (!properties.isEnabled() || !isWriteMethod(request.getMethod()) || !hasSessionPrincipal(handler)) {
            return true;
        }

        String idempotencyKey = request.getHeader(IDEMPOTENCY_KEY_HEADER);
        if (!StringUtils.hasText(idempotencyKey)) {
            return true;
        }

        SessionPrincipal principal = accessTokenSessionResolver.resolve(request);
        String redisKey = RedisKeys.apiIdempotency(
                principal.getUserId(),
                request.getMethod(),
                request.getRequestURI(),
                RedisFixedWindowRateLimiter.sha256Hex(idempotencyKey));
        Duration ttl = Duration.ofSeconds(Math.max(1L, properties.getTtlSeconds()));
        if (idempotencyStore.putIfAbsent(redisKey, ttl)) {
            request.setAttribute(ACQUIRED_KEY_ATTRIBUTE, redisKey);
            return true;
        }

        response.setStatus(HttpServletResponse.SC_CONFLICT);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":40901,\"message\":\"请求正在处理或已处理\"}");
        return false;
    }

    @Override
    public void afterCompletion(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull Object handler,
            @Nullable Exception ex) {
        Object attr = request.getAttribute(ACQUIRED_KEY_ATTRIBUTE);
        if (!(attr instanceof String redisKey)) {
            return;
        }
        request.removeAttribute(ACQUIRED_KEY_ATTRIBUTE);
        if (ex != null || response.getStatus() >= HttpServletResponse.SC_INTERNAL_SERVER_ERROR) {
            try {
                idempotencyStore.release(redisKey);
            } catch (RuntimeException ignored) {
                // 清理失败不覆盖业务异常或响应状态，占位键仍受 TTL 兜底过期。
            }
        }
    }

    private boolean isWriteMethod(String method) {
        return HttpMethod.POST.matches(method)
                || HttpMethod.PUT.matches(method)
                || HttpMethod.DELETE.matches(method);
    }

    private boolean hasSessionPrincipal(Object handler) {
        if (!(handler instanceof HandlerMethod handlerMethod)) {
            return false;
        }
        for (var parameter : handlerMethod.getMethodParameters()) {
            if (SessionPrincipal.class.isAssignableFrom(parameter.getParameterType())) {
                return true;
            }
        }
        return false;
    }
}
