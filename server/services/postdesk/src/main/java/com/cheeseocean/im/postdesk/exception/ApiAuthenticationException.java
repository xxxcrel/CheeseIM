package com.cheeseocean.im.postdesk.exception;

import com.cheeseocean.im.common.api.enums.ErrorCode;

/**
 * HTTP access token 缺失、无效或对应 session 已失效。
 *
 * @author xxxcrel
 */
public class ApiAuthenticationException extends RuntimeException {

    private final ErrorCode errorCode;

    public ApiAuthenticationException(String message) {
        this(ErrorCode.TOKEN_INVALID, message);
    }

    public ApiAuthenticationException(ErrorCode errorCode, String message) {
        super(message);
        this.errorCode = errorCode != null && errorCode != ErrorCode.SUCCESS
                ? errorCode
                : ErrorCode.TOKEN_INVALID;
    }

    public ErrorCode getErrorCode() {
        return errorCode;
    }
}
