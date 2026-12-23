package com.cheeseocean.im.opscenter.web;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 运维管理端统一 HTTP 错误响应体（独立于 C 端 DTO）。
 *
 * @author xxxcrel
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class OpsErrorResponse {

    private int code;
    private String message;
    private String requestId;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<FieldError> fieldErrors;

    public OpsErrorResponse(int code, String message, String requestId) {
        this(code, message, requestId, null);
    }

    /**
     * 字段级校验失败明细，仅输出公开字段名与稳定原因标识。
     */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FieldError {

        private String field;
        private String code;
    }
}
