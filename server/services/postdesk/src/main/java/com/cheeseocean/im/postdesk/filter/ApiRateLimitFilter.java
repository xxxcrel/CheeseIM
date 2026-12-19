package com.cheeseocean.im.postdesk.filter;

import com.cheeseocean.im.common.core.auth.ImTokenService;
import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.postdesk.auth.AccessTokenSessionResolver;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jspecify.annotations.NonNull;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

/**
 * HTTP API 跨副本固定窗口限流。
 *
 * <p>默认只使用 TCP peer 地址，避免直接信任客户端伪造的转发头。部署在受控代理后时，
 * 必须显式配置可信代理跳数后才解析 {@code X-Forwarded-For}。</p>
 *
 * <p>Redis 故障时按入口可用性策略 fail-open，但记录 unavailable 指标；边缘网关仍应提供
 * 独立的连接数、带宽和 DDoS 防护，本过滤器只承担应用层第二道限流。</p>
 *
 * @author xxxcrel
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class ApiRateLimitFilter extends OncePerRequestFilter {

    private final RedisFixedWindowRateLimiter rateLimiter;
    private final ImTokenService tokenService;
    private final ApiRateLimitProperties properties;
    private final boolean enabled;
    private final long requestsPerWindow;
    private final long authenticatedIpRequestsPerWindow;
    private final int trustedProxyHops;

    @Autowired
    public ApiRateLimitFilter(
            StringRedisTemplate redisTemplate,
            ObjectProvider<ImTokenService> tokenServiceProvider,
            ApiRateLimitProperties properties) {
        this(redisTemplate,
                Clock.systemUTC(),
                tokenServiceProvider == null ? null : tokenServiceProvider.getIfAvailable(),
                properties,
                properties.isEnabled(),
                properties.getRequestsPerWindow(),
                properties.getAuthenticatedIpRequestsPerWindow(),
                properties.getWindowSeconds(),
                properties.getTrustedProxyHops(),
                properties.getFailOpenRetryMillis());
    }

    ApiRateLimitFilter(
            StringRedisTemplate redisTemplate,
            Clock clock,
            boolean enabled,
            long requestsPerWindow,
            long windowSeconds,
            int trustedProxyHops,
            long failOpenRetryMillis) {
        this(redisTemplate, clock, null, null, enabled, requestsPerWindow, requestsPerWindow,
                windowSeconds, trustedProxyHops, failOpenRetryMillis);
    }

    ApiRateLimitFilter(
            StringRedisTemplate redisTemplate,
            Clock clock,
            boolean enabled,
            long requestsPerWindow,
            long authenticatedIpRequestsPerWindow,
            long windowSeconds,
            int trustedProxyHops,
            long failOpenRetryMillis) {
        this(redisTemplate, clock, null, null, enabled, requestsPerWindow, authenticatedIpRequestsPerWindow,
                windowSeconds, trustedProxyHops, failOpenRetryMillis);
    }

    ApiRateLimitFilter(
            StringRedisTemplate redisTemplate,
            Clock clock,
            ImTokenService tokenService,
            boolean enabled,
            long requestsPerWindow,
            long authenticatedIpRequestsPerWindow,
            long windowSeconds,
            int trustedProxyHops,
            long failOpenRetryMillis) {
        this(redisTemplate, clock, tokenService, null, enabled, requestsPerWindow,
                authenticatedIpRequestsPerWindow, windowSeconds, trustedProxyHops, failOpenRetryMillis);
    }

    private ApiRateLimitFilter(
            StringRedisTemplate redisTemplate,
            Clock clock,
            ImTokenService tokenService,
            ApiRateLimitProperties properties,
            boolean enabled,
            long requestsPerWindow,
            long authenticatedIpRequestsPerWindow,
            long windowSeconds,
            int trustedProxyHops,
            long failOpenRetryMillis) {
        this.rateLimiter = new RedisFixedWindowRateLimiter(
                redisTemplate, clock, windowSeconds, failOpenRetryMillis, "");
        this.tokenService = tokenService;
        this.properties = properties;
        this.enabled = enabled;
        this.requestsPerWindow = Math.min(1_000_000_000L, Math.max(1L, requestsPerWindow));
        this.authenticatedIpRequestsPerWindow = Math.min(
                1_000_000_000L, Math.max(this.requestsPerWindow, authenticatedIpRequestsPerWindow));
        this.trustedProxyHops = Math.min(10, Math.max(0, trustedProxyHops));
    }

    @Override
    protected boolean shouldNotFilter(@NonNull HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null || !uri.startsWith("/api/")) {
            return true;
        }
        // S2S 管理面独立受 ServerApiAuthFilter 密钥与 IP 白名单保护，不落入 C 端匿名 IP 限流桶。
        return uri.startsWith("/api/server/");
    }

    @Override
    protected void doFilterInternal(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull FilterChain filterChain) throws ServletException, IOException {
        boolean currentEnabled = properties != null ? properties.isEnabled() : enabled;
        if (!currentEnabled) {
            filterChain.doFilter(request, response);
            return;
        }

        long now = rateLimiter.nowMillis();
        String key = RedisKeys.apiRateLimit(
                RedisFixedWindowRateLimiter.sha256Hex(resolveClientAddress(request)),
                rateLimiter.windowBucket(now));
        String authHeader = request.getHeader("Authorization");
        long anonLimit = properties != null
                ? Math.min(1_000_000_000L, Math.max(1L, properties.getRequestsPerWindow()))
                : requestsPerWindow;
        long authLimit = properties != null
                ? Math.min(1_000_000_000L, Math.max(anonLimit, properties.getAuthenticatedIpRequestsPerWindow()))
                : authenticatedIpRequestsPerWindow;
        long effectiveLimit = hasVerifiedBearerToken(request, authHeader) ? authLimit : anonLimit;
        if (rateLimiter.allow(key, effectiveLimit, now)) {
            filterChain.doFilter(request, response);
            return;
        }
        rateLimiter.writeTooManyRequests(response, now);
    }

    /**
     * 仅对通过本地 HS256 验签且未过期的 Bearer Token 放宽共享出口 IP 限额，
     * 阻止伪造 {@code Authorization: Bearer xxx} 头绕过匿名限流。
     */
    private boolean hasVerifiedBearerToken(HttpServletRequest request, String authHeader) {
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            return false;
        }
        String rawToken = authHeader.substring("Bearer ".length()).trim();
        if (rawToken.isEmpty()) {
            return false;
        }
        if (tokenService == null) {
            return true;
        }
        try {
            var verified = tokenService.parseAndVerify(rawToken);
            if (verified != null) {
                // 缓存已验签 Token 主体供下游 AccessTokenSessionResolver 复用，消除单请求双次 HS256 验签。
                request.setAttribute(
                        AccessTokenSessionResolver.REQUEST_PRE_VERIFIED_TOKEN_ATTRIBUTE,
                        verified);
                request.setAttribute(
                        AccessTokenSessionResolver.REQUEST_PRE_VERIFIED_RAW_TOKEN_ATTRIBUTE,
                        rawToken);
                return true;
            }
            return false;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private String resolveClientAddress(HttpServletRequest request) {
        if (trustedProxyHops > 0) {
            Enumeration<String> headerValues = request.getHeaders("X-Forwarded-For");
            List<String> chain = new ArrayList<>();
            if (headerValues != null) {
                while (headerValues.hasMoreElements()) {
                    String value = headerValues.nextElement();
                    if (value == null || value.isBlank()) {
                        continue;
                    }
                    for (String part : value.split(",")) {
                        String trimmed = part.trim();
                        if (!trimmed.isEmpty()) {
                            chain.add(trimmed);
                        }
                    }
                }
            }
            if (!chain.isEmpty()) {
                int clientIndex = chain.size() - trustedProxyHops;
                if (clientIndex >= 0 && clientIndex < chain.size()) {
                    return chain.get(clientIndex);
                }
            }
        }
        String remoteAddress = request.getRemoteAddr();
        return remoteAddress == null || remoteAddress.isBlank() ? "unknown" : remoteAddress;
    }
}
