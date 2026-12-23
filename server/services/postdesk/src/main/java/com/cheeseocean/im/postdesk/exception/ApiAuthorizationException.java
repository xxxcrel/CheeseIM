package com.cheeseocean.im.postdesk.exception;

import com.cheeseocean.im.common.api.enums.ErrorCode;

/**
 * 当前主体已认证，但无权操作请求中指定的资源。
 *
 * @author xxxcrel
 */
public class ApiAuthorizationException extends RuntimeException {

    private final ErrorCode errorCode;

    public ApiAuthorizationException(String message) {
        this(ErrorCode.ACCESS_DENIED, message);
    }

    public ApiAuthorizationException(ErrorCode errorCode, String message) {
        super(message);
        this.errorCode = errorCode != null && errorCode != ErrorCode.SUCCESS
                ? errorCode
                : ErrorCode.ACCESS_DENIED;
    }

    public ErrorCode getErrorCode() {
        return errorCode;
    }
}
