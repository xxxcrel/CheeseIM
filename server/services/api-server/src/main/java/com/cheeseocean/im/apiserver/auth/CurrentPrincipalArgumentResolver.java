package com.cheeseocean.im.apiserver.auth;

import com.cheeseocean.im.common.api.session.SessionPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.springframework.core.MethodParameter;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

/**
 * 将 HTTP Bearer access token 解析为当前请求对应的会话主体。
 *
 * @author xxxcrel
 */
@Component
public class CurrentPrincipalArgumentResolver implements HandlerMethodArgumentResolver {

    private final AccessTokenSessionResolver accessTokenSessionResolver;

    public CurrentPrincipalArgumentResolver(AccessTokenSessionResolver accessTokenSessionResolver) {
        this.accessTokenSessionResolver = accessTokenSessionResolver;
    }

    @Override
    public boolean supportsParameter(@NonNull MethodParameter parameter) {
        return SessionPrincipal.class.isAssignableFrom(parameter.getParameterType());
    }

    @Override
    public @Nullable Object resolveArgument(
            @NonNull MethodParameter parameter,
            @Nullable ModelAndViewContainer mavContainer,
            @NonNull NativeWebRequest webRequest,
            @Nullable WebDataBinderFactory binderFactory) {
        HttpServletRequest request = webRequest.getNativeRequest(HttpServletRequest.class);
        if (request != null) {
            Object cached = request.getAttribute(AccessTokenSessionResolver.REQUEST_PRINCIPAL_ATTRIBUTE);
            if (cached instanceof SessionPrincipal principal) {
                return principal;
            }
        }
        return accessTokenSessionResolver.resolve(webRequest.getHeader("Authorization"));
    }
}
