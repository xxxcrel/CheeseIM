package com.cheeseocean.im.opscenter.security;

/**
 * 运维能力授权扩展接口；开发期默认由 {@link PermitAllCapabilityAuthorizer} 全放行。
 *
 * @author xxxcrel
 */
public interface OpsCapabilityAuthorizer {

    /**
     * 校验操作人是否具备目标能力点权限；拒绝时抛出异常。
     */
    void checkAllowed(String operatorName, String capability);
}
