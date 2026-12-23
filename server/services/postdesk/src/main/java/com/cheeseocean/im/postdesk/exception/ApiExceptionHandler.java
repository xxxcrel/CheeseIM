package com.cheeseocean.im.postdesk.exception;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.ArrayList;
import java.util.List;

/**
 * API Server 统一异常处理，经 {@link HttpErrorMapper} 输出契约错误码与安全英文提示。
 *
 * @author xxxcrel
 */
@RestControllerAdvice(basePackages = "com.cheeseocean.im.postdesk.controller")
public class ApiExceptionHandler {

    private static final Logger log = CommonLoggers.POSTDESK;

    /**
     * 处理非法参数异常，统一归入 {@link ErrorCode#INVALID_PARAM} 且不透传异常原文。
     */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiErrorResponse> handleIllegalArgument(
            IllegalArgumentException e,
            HttpServletRequest request) {
        String requestId = HttpErrorMapper.resolveRequestId(request);
        log.debug("event=http_invalid_argument requestId={} errorCode={}",
                requestId, ErrorCode.INVALID_PARAM.getCode());
        return HttpErrorMapper.toResponse(ErrorCode.INVALID_PARAM, request);
    }

    /**
     * 处理请求体或参数校验失败，返回稳定字段级错误码而不暴露拒绝值。
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiErrorResponse> handleValidationException(
            MethodArgumentNotValidException e,
            HttpServletRequest request) {
        List<ApiErrorResponse.FieldError> fieldErrors = toFieldErrors(e.getBindingResult().getFieldErrors());
        String requestId = HttpErrorMapper.resolveRequestId(request);
        log.debug("event=http_validation_failed requestId={} errorCode={} fieldCount={}",
                requestId, ErrorCode.INVALID_PARAM.getCode(), fieldErrors.size());
        return HttpErrorMapper.toValidationResponse(fieldErrors, request);
    }

    /**
     * 处理表单/查询参数绑定失败，返回稳定字段级错误码而不暴露拒绝值。
     */
    @ExceptionHandler(BindException.class)
    public ResponseEntity<ApiErrorResponse> handleBindException(
            BindException e,
            HttpServletRequest request) {
        List<ApiErrorResponse.FieldError> fieldErrors = toFieldErrors(e.getBindingResult().getFieldErrors());
        String requestId = HttpErrorMapper.resolveRequestId(request);
        log.debug("event=http_bind_failed requestId={} errorCode={} fieldCount={}",
                requestId, ErrorCode.INVALID_PARAM.getCode(), fieldErrors.size());
        return HttpErrorMapper.toValidationResponse(fieldErrors, request);
    }

    /**
     * 处理路径或查询参数类型不匹配。
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiErrorResponse> handleTypeMismatchException(
            MethodArgumentTypeMismatchException e,
            HttpServletRequest request) {
        String requestId = HttpErrorMapper.resolveRequestId(request);
        String field = e.getName() == null || e.getName().isBlank() ? "parameter" : e.getName();
        log.debug("event=http_type_mismatch requestId={} errorCode={} field={}",
                requestId, ErrorCode.INVALID_PARAM.getCode(), field);
        return HttpErrorMapper.toValidationResponse(
                List.of(new ApiErrorResponse.FieldError(field, "TYPE_MISMATCH")),
                request);
    }

    /**
     * 处理缺失必填查询参数。
     */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ApiErrorResponse> handleMissingParamException(
            MissingServletRequestParameterException e,
            HttpServletRequest request) {
        String requestId = HttpErrorMapper.resolveRequestId(request);
        String field = e.getParameterName() == null || e.getParameterName().isBlank()
                ? "parameter"
                : e.getParameterName();
        log.debug("event=http_missing_param requestId={} errorCode={} field={}",
                requestId, ErrorCode.INVALID_PARAM.getCode(), field);
        return HttpErrorMapper.toValidationResponse(
                List.of(new ApiErrorResponse.FieldError(field, "REQUIRED")),
                request);
    }

    /**
     * 处理不可读或格式非法的 JSON 请求体。
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiErrorResponse> handleMessageNotReadable(
            HttpMessageNotReadableException e,
            HttpServletRequest request) {
        String requestId = HttpErrorMapper.resolveRequestId(request);
        log.debug("event=http_body_not_readable requestId={} errorCode={}",
                requestId, ErrorCode.INVALID_PARAM.getCode());
        return HttpErrorMapper.toResponse(ErrorCode.INVALID_PARAM, request);
    }

    /**
     * 处理未捕获空指针异常，对外统一返回 500 与 1005。
     */
    @ExceptionHandler(NullPointerException.class)
    public ResponseEntity<ApiErrorResponse> handleNullPointerException(
            NullPointerException e,
            HttpServletRequest request) {
        String requestId = HttpErrorMapper.resolveRequestId(request);
        log.error("event=http_unhandled_npe requestId={} errorCode={}",
                requestId, ErrorCode.INTERNAL_ERROR.getCode(), SafeLogSanitizer.sanitizeThrowable(e));
        return HttpErrorMapper.toResponse(ErrorCode.INTERNAL_ERROR, request);
    }

    /**
     * 处理未分类运行时异常，对外统一返回 500 与 1005。
     */
    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<ApiErrorResponse> handleRuntimeException(
            RuntimeException e,
            HttpServletRequest request) {
        String requestId = HttpErrorMapper.resolveRequestId(request);
        log.error("event=http_unhandled_runtime_exception requestId={} errorCode={} exception={}",
                requestId, ErrorCode.INTERNAL_ERROR.getCode(), e.getClass().getSimpleName(),
                SafeLogSanitizer.sanitizeThrowable(e));
        return HttpErrorMapper.toResponse(ErrorCode.INTERNAL_ERROR, request);
    }

    /**
     * 处理未分类受检异常，对外统一返回 500 与 1005。
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiErrorResponse> handleException(
            Exception e,
            HttpServletRequest request) {
        String requestId = HttpErrorMapper.resolveRequestId(request);
        log.error("event=http_unhandled_exception requestId={} errorCode={} exception={}",
                requestId, ErrorCode.INTERNAL_ERROR.getCode(), e.getClass().getSimpleName(),
                SafeLogSanitizer.sanitizeThrowable(e));
        return HttpErrorMapper.toResponse(ErrorCode.INTERNAL_ERROR, request);
    }

    /**
     * 认证失败统一返回 401，并按错误类型归入 1003 或 1009。
     */
    @ExceptionHandler(ApiAuthenticationException.class)
    public ResponseEntity<ApiErrorResponse> handleAuthentication(
            ApiAuthenticationException exception,
            HttpServletRequest request) {
        ErrorCode effective = HttpErrorMapper.normalizeErrorCode(exception.getErrorCode());
        log.debug("event=http_auth_rejected requestId={} errorCode={}",
                HttpErrorMapper.resolveRequestId(request), effective.getCode());
        return HttpErrorMapper.toResponse(effective, request);
    }

    /**
     * 跨模块业务异常统一按契约映射 HTTP 状态与安全英文提示。
     */
    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ApiErrorResponse> handleBusinessException(
            BusinessException exception,
            HttpServletRequest request) {
        ErrorCode effective = HttpErrorMapper.normalizeErrorCode(exception.getErrorCode());
        String requestId = HttpErrorMapper.resolveRequestId(request);
        if (effective == ErrorCode.SERVICE_UNAVAILABLE || effective == ErrorCode.INTERNAL_ERROR) {
            log.warn("event=http_business_rejected requestId={} errorCode={}", requestId, effective.getCode());
        } else {
            log.debug("event=http_business_rejected requestId={} errorCode={}", requestId, effective.getCode());
        }
        return HttpErrorMapper.toResponse(effective, request);
    }

    /**
     * 已认证主体越权操作统一返回 403 与 1012。
     */
    @ExceptionHandler(ApiAuthorizationException.class)
    public ResponseEntity<ApiErrorResponse> handleAuthorization(
            ApiAuthorizationException exception,
            HttpServletRequest request) {
        ErrorCode effective = HttpErrorMapper.normalizeErrorCode(exception.getErrorCode());
        log.debug("event=http_authz_denied requestId={} errorCode={}",
                HttpErrorMapper.resolveRequestId(request), effective.getCode());
        return HttpErrorMapper.toResponse(effective, request);
    }

    private static List<ApiErrorResponse.FieldError> toFieldErrors(List<FieldError> fieldErrors) {
        List<ApiErrorResponse.FieldError> result = new ArrayList<>(fieldErrors.size());
        for (FieldError fieldError : fieldErrors) {
            result.add(new ApiErrorResponse.FieldError(
                    fieldError.getField(),
                    HttpErrorMapper.resolveFieldErrorCode(fieldError)));
        }
        return result;
    }
}
