package com.cheeseocean.im.opscenter.security;

import com.cheeseocean.im.common.ops.OpsAgentHeaders;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 拦截标注 {@link RequiresCapability} 的控制面方法并委托 {@link OpsCapabilityAuthorizer} 校验。
 *
 * @author xxxcrel
 */
@Component
public class OpsCapabilityInterceptor implements HandlerInterceptor {

    private final OpsCapabilityAuthorizer authorizer;

    public OpsCapabilityInterceptor(OpsCapabilityAuthorizer authorizer) {
        this.authorizer = authorizer;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (handler instanceof HandlerMethod method) {
            RequiresCapability annotation = method.getMethodAnnotation(RequiresCapability.class);
            if (annotation != null) {
                String operator = request.getHeader(OpsAgentHeaders.OPERATOR);
                authorizer.checkAllowed(operator == null || operator.isBlank() ? "dev" : operator.trim(),
                        annotation.value());
            }
        }
        return true;
    }
}
