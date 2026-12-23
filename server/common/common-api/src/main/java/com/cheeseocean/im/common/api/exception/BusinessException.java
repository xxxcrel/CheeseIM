package com.cheeseocean.im.common.api.exception;

import com.cheeseocean.im.common.api.enums.ErrorCode;

/**
 * 可跨模块传递的业务异常。
 *
 * <p>异常只携带稳定错误码和对外描述，不向 HTTP/RPC 调用方泄露底层技术异常。</p>
 *
 * @author xxxcrel
 */
public class BusinessException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final ErrorCode errorCode;

    public BusinessException(ErrorCode errorCode) {
        this(errorCode, null);
    }

    public BusinessException(ErrorCode errorCode, String message) {
        super(resolveMessage(normalizeErrorCode(errorCode), message));
        this.errorCode = normalizeErrorCode(errorCode);
    }

    public ErrorCode getErrorCode() {
        return errorCode;
    }

    private static ErrorCode normalizeErrorCode(ErrorCode errorCode) {
        return errorCode != null ? errorCode : ErrorCode.INTERNAL_ERROR;
    }

    private static String resolveMessage(ErrorCode errorCode, String message) {
        return message == null || message.isBlank() ? errorCode.getDesc() : message;
    }
}
