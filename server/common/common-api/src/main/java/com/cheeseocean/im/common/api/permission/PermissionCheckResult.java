package com.cheeseocean.im.common.api.permission;

import lombok.Data;

import java.io.Serializable;

/**
 * 会话权限校验的跨模块结果。
 *
 * @author xxxcrel
 */
@Data
public class PermissionCheckResult implements Serializable {

    private boolean allowed;
    private String code;
    private String message;

    public static PermissionCheckResult allow() {
        PermissionCheckResult result = new PermissionCheckResult();
        result.allowed = true;
        result.code = "OK";
        result.message = "allowed";
        return result;
    }

    public static PermissionCheckResult deny(String code, String message) {
        PermissionCheckResult result = new PermissionCheckResult();
        result.allowed = false;
        result.code = code;
        result.message = message;
        return result;
    }
}
