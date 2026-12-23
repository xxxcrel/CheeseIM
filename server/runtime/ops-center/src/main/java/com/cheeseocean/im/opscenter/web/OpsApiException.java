package com.cheeseocean.im.opscenter.web;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import org.springframework.http.HttpStatus;

/**
 * 运维管理端保留 HTTP 状态与稳定业务码的内部异常。
 *
 * @author xxxcrel
 */
public class OpsApiException extends RuntimeException {

    private final HttpStatus status;
    private final ErrorCode errorCode;

    public OpsApiException(HttpStatus status, ErrorCode errorCode) {
        this(status, errorCode, null);
    }

    public OpsApiException(HttpStatus status, ErrorCode errorCode, Throwable cause) {
        super(errorCode != null ? errorCode.name() : ErrorCode.INTERNAL_ERROR.name(), cause);
        this.status = status != null ? status : HttpStatus.INTERNAL_SERVER_ERROR;
        this.errorCode = errorCode != null && errorCode != ErrorCode.SUCCESS
                ? errorCode
                : ErrorCode.INTERNAL_ERROR;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public ErrorCode getErrorCode() {
        return errorCode;
    }
}
