package com.cheeseocean.im.apiserver.auth;

import com.cheeseocean.im.apiserver.exception.ApiAuthenticationException;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.api.session.SessionQueryService;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 解析 HTTP Bearer access token，并映射成当前会话主体。
 */
@Component("socialAccessTokenSessionResolver")
public class AccessTokenSessionResolver {

    public static final String REQUEST_PRINCIPAL_ATTRIBUTE = AccessTokenSessionResolver.class.getName() + ".principal";

    private final SessionQueryService sessionQueryService;
    private final LocalAccessTokenVerifier localVerifier;

    @Autowired
    public AccessTokenSessionResolver(SessionQueryService sessionQueryService,
                                      ObjectProvider<LocalAccessTokenVerifier> localVerifierProvider) {
        this.sessionQueryService = sessionQueryService;
        this.localVerifier = localVerifierProvider.getIfAvailable();
    }

    public AccessTokenSessionResolver(SessionQueryService sessionQueryService) {
        this.sessionQueryService = sessionQueryService;
        this.localVerifier = null;
    }

    public SessionPrincipal resolve(String authorization) {
        if (!StringUtils.hasText(authorization) || !authorization.startsWith("Bearer ")) {
            throw new ApiAuthenticationException("access token missing");
        }
        String token = authorization.substring("Bearer ".length()).trim();
        if (localVerifier != null && localVerifier.isEnabled()) {
            LocalAccessTokenVerifier.Outcome outcome = localVerifier.verify(token);
            if (outcome.status() == LocalAccessTokenVerifier.Status.VERIFIED) {
                ImMetrics.apiAuth("local_hit");
                return outcome.principal();
            }
            if (outcome.status() == LocalAccessTokenVerifier.Status.REJECTED) {
                ImMetrics.apiAuth("local_rejected");
                throw new ApiAuthenticationException(outcome.reason());
            }
            ImMetrics.apiAuth("dubbo_fallback");
        }
        SessionPrincipal session;
        try {
            session = sessionQueryService.getByAccessToken(token);
        } catch (IllegalStateException exception) {
            throw new ApiAuthenticationException(exception.getMessage());
        }
        if (session == null || !session.isActive()) {
            throw new ApiAuthenticationException("session invalid");
        }
        return session;
    }

    /**
     * 解析并缓存当前请求主体，供幂等拦截器与 Controller 参数解析器共享。
     */
    public SessionPrincipal resolve(HttpServletRequest request) {
        Object cached = request.getAttribute(REQUEST_PRINCIPAL_ATTRIBUTE);
        if (cached instanceof SessionPrincipal principal) {
            return principal;
        }
        SessionPrincipal principal = resolve(request.getHeader("Authorization"));
        request.setAttribute(REQUEST_PRINCIPAL_ATTRIBUTE, principal);
        return principal;
    }
}
