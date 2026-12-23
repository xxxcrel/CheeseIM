package com.cheeseocean.im.postdesk.exception;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * HTTP 控制面统一错误响应体。
 *
 * <p>仅输出稳定业务数字码、安全英文提示、请求关联 ID 与可选字段错误标识，
 * 不携带用户输入、拒绝值、异常原文或堆栈信息。</p>
 *
 * @author xxxcrel
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ApiErrorResponse {

    private int code;
    private String message;
    private String requestId;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<FieldError> fieldErrors;

    public ApiErrorResponse(int code, String message, String requestId) {
        this(code, message, requestId, null);
    }

    /**
     * 字段级校验失败明细，仅包含公开字段名与稳定原因标识。
     */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FieldError {

        private String field;
        private String code;
    }
}
