package com.cheeseocean.im.postdesk.auth;

import com.cheeseocean.im.postdesk.exception.ApiAuthenticationException;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.core.auth.ImTokenAuthenticator;
import com.cheeseocean.im.common.core.auth.ImTokenPrincipal;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 解析 HTTP Bearer IM Token，本地完成 HS256 验签与单 key Redis 撤销检查并映射为 {@link SessionPrincipal}。
 *
 * @author xxxcrel
 */
@Component("socialAccessTokenSessionResolver")
@RequiredArgsConstructor
public class AccessTokenSessionResolver {

    public static final String REQUEST_PRINCIPAL_ATTRIBUTE = AccessTokenSessionResolver.class.getName() + ".principal";
    public static final String REQUEST_TOKEN_PRINCIPAL_ATTRIBUTE = AccessTokenSessionResolver.class.getName() + ".tokenPrincipal";
    public static final String REQUEST_PRE_VERIFIED_TOKEN_ATTRIBUTE =
            AccessTokenSessionResolver.class.getName() + ".preVerifiedTokenPrincipal";
    public static final String REQUEST_PRE_VERIFIED_RAW_TOKEN_ATTRIBUTE =
            AccessTokenSessionResolver.class.getName() + ".preVerifiedRawToken";

    private final ImTokenAuthenticator tokenAuthenticator;

    public SessionPrincipal resolve(String authorization) {
        return resolveTokenPrincipal(authorization).toSessionPrincipal();
    }

    public ImTokenPrincipal resolveTokenPrincipal(String authorization) {
        if (!StringUtils.hasText(authorization) || !authorization.startsWith("Bearer ")) {
            throw new ApiAuthenticationException(ErrorCode.TOKEN_INVALID, "access token missing");
        }
        String token = authorization.substring("Bearer ".length()).trim();
        try {
            ImTokenPrincipal principal = tokenAuthenticator.authenticate(token);
            ImMetrics.apiAuth("local_hit");
            return principal;
        } catch (BusinessException exception) {
            ImMetrics.apiAuth("local_rejected");
            if (!isCredentialFailure(exception.getErrorCode())) {
                throw exception;
            }
            throw new ApiAuthenticationException(exception.getErrorCode(), exception.getMessage());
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
        String authorization = request.getHeader("Authorization");
        ImTokenPrincipal tokenPrincipal = resolveWithPreVerified(request, authorization);
        SessionPrincipal principal = tokenPrincipal.toSessionPrincipal();
        request.setAttribute(REQUEST_TOKEN_PRINCIPAL_ATTRIBUTE, tokenPrincipal);
        request.setAttribute(REQUEST_PRINCIPAL_ATTRIBUTE, principal);
        return principal;
    }

    private ImTokenPrincipal resolveWithPreVerified(HttpServletRequest request, String authorization) {
        Object preVerified = request.getAttribute(REQUEST_PRE_VERIFIED_TOKEN_ATTRIBUTE);
        Object preVerifiedRaw = request.getAttribute(REQUEST_PRE_VERIFIED_RAW_TOKEN_ATTRIBUTE);
        if (preVerified instanceof ImTokenPrincipal verifiedPrincipal
                && preVerifiedRaw instanceof String rawToken
                && StringUtils.hasText(authorization)
                && authorization.startsWith("Bearer ")
                && rawToken.equals(authorization.substring("Bearer ".length()).trim())) {
            try {
                // 复用限流层已完成的 HS256 验签结果，仅执行 Redis 撤销校验，消除单请求双次验签开销。
                tokenAuthenticator.verifyNotRevoked(verifiedPrincipal);
                ImMetrics.apiAuth("local_hit");
                return verifiedPrincipal;
            } catch (BusinessException exception) {
                ImMetrics.apiAuth("local_rejected");
                if (!isCredentialFailure(exception.getErrorCode())) {
                    throw exception;
                }
                throw new ApiAuthenticationException(exception.getErrorCode(), exception.getMessage());
            }
        }
        return resolveTokenPrincipal(authorization);
    }

    private static boolean isCredentialFailure(ErrorCode errorCode) {
        return errorCode == ErrorCode.TOKEN_INVALID || errorCode == ErrorCode.AUTHENTICATION_FAILED;
    }
}
