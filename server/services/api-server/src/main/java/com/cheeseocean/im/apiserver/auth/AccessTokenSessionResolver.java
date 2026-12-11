package com.cheeseocean.im.apiserver.auth;

import com.cheeseocean.im.apiserver.exception.ApiAuthenticationException;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.core.auth.ImTokenAuthenticator;
import com.cheeseocean.im.common.core.auth.ImTokenPrincipal;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 解析 HTTP Bearer IM Token，本地完成 HS256 验签与单 key Redis 撤销检查并映射为 {@link SessionPrincipal}。
 *
 * @author xxxcrel
 */
@Component("socialAccessTokenSessionResolver")
public class AccessTokenSessionResolver {

    public static final String REQUEST_PRINCIPAL_ATTRIBUTE = AccessTokenSessionResolver.class.getName() + ".principal";
    public static final String REQUEST_TOKEN_PRINCIPAL_ATTRIBUTE = AccessTokenSessionResolver.class.getName() + ".tokenPrincipal";

    private final ImTokenAuthenticator tokenAuthenticator;

    public AccessTokenSessionResolver(ImTokenAuthenticator tokenAuthenticator) {
        this.tokenAuthenticator = tokenAuthenticator;
    }

    public SessionPrincipal resolve(String authorization) {
        return resolveTokenPrincipal(authorization).toSessionPrincipal();
    }

    public ImTokenPrincipal resolveTokenPrincipal(String authorization) {
        if (!StringUtils.hasText(authorization) || !authorization.startsWith("Bearer ")) {
            throw new ApiAuthenticationException("access token missing");
        }
        String token = authorization.substring("Bearer ".length()).trim();
        try {
            ImTokenPrincipal principal = tokenAuthenticator.authenticate(token);
            ImMetrics.apiAuth("local_hit");
            return principal;
        } catch (BusinessException exception) {
            ImMetrics.apiAuth("local_rejected");
            if (exception.getErrorCode() == ErrorCode.USER_BANNED) {
                throw exception;
            }
            throw new ApiAuthenticationException(exception.getMessage());
        }
    }

    /**
     * 解析并缓存当前请求主体，供幂等拦截器与 Controller 参数解析器共享。
     */
    public SessionPrincipal resolve(HttpServletRequest request) {
        Object cached = request.getAttribute(REQUEST_PRINCIPAL_ATTRIBUTE);
        if (cached instanceof SessionPrincipal principal) {
            return principal;
        }
        ImTokenPrincipal tokenPrincipal = resolveTokenPrincipal(request.getHeader("Authorization"));
        SessionPrincipal principal = tokenPrincipal.toSessionPrincipal();
        request.setAttribute(REQUEST_TOKEN_PRINCIPAL_ATTRIBUTE, tokenPrincipal);
        request.setAttribute(REQUEST_PRINCIPAL_ATTRIBUTE, principal);
        return principal;
    }
}
