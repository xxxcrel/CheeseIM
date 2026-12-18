package com.cheeseocean.im.opscenter.security;

import org.springframework.stereotype.Component;

/**
 * 开发期内网/回环默认全放行授权实现。
 *
 * @author xxxcrel
 */
@Component
public class PermitAllCapabilityAuthorizer implements OpsCapabilityAuthorizer {

    @Override
    public void checkAllowed(String operatorName, String capability) {
        // 开发期由回环与内网边界保护，预留能力点切面供后续接入 RBAC。
    }
}
