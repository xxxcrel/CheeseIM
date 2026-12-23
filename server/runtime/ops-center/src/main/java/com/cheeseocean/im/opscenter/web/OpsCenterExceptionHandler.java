package com.cheeseocean.im.opscenter.web;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code ops-center} 统一 HTTP 错误适配器，保留管理端状态码并清除异常原文。
 *
 * @author xxxcrel
 */
@RestControllerAdvice(basePackageClasses = OpsCenterController.class)
public class OpsCenterExceptionHandler {

    private static final Logger log = CommonLoggers.OPS;

    @ExceptionHandler(OpsApiException.class)
    public ResponseEntity<OpsErrorResponse> handleOpsApiException(
            OpsApiException exception,
            HttpServletRequest request) {
        return OpsErrorMapper.toResponse(exception.getStatus(), exception.getErrorCode(), request);
    }

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<OpsErrorResponse> handleBusinessException(
            BusinessException exception,
            HttpServletRequest request) {
        ErrorCode errorCode = OpsErrorMapper.normalizeErrorCode(exception.getErrorCode());
        return OpsErrorMapper.toResponse(OpsErrorMapper.mapStatus(errorCode), errorCode, request);
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<OpsErrorResponse> handleResponseStatusException(
            ResponseStatusException exception,
            HttpServletRequest request) {
        ErrorCode errorCode = OpsErrorMapper.mapStatusCodeToErrorCode(exception.getStatusCode());
        return OpsErrorMapper.toResponse(exception.getStatusCode(), errorCode, request);
    }

    @ExceptionHandler(SecurityException.class)
    public ResponseEntity<OpsErrorResponse> handleSecurityException(
            SecurityException exception,
            HttpServletRequest request) {
        return OpsErrorMapper.toResponse(HttpStatus.FORBIDDEN, ErrorCode.ACCESS_DENIED, request);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<OpsErrorResponse> handleValidationException(
            MethodArgumentNotValidException exception,
            HttpServletRequest request) {
        List<OpsErrorResponse.FieldError> fieldErrors = toFieldErrors(exception.getBindingResult().getFieldErrors());
        log.debug("event=ops_validation_failed requestId={} errorCode={} fieldCount={}",
                OpsErrorMapper.resolveRequestId(request), ErrorCode.INVALID_PARAM.getCode(), fieldErrors.size());
        return OpsErrorMapper.toValidationResponse(fieldErrors, request);
    }

    @ExceptionHandler(BindException.class)
    public ResponseEntity<OpsErrorResponse> handleBindException(
            BindException exception,
            HttpServletRequest request) {
        List<OpsErrorResponse.FieldError> fieldErrors = toFieldErrors(exception.getBindingResult().getFieldErrors());
        log.debug("event=ops_bind_failed requestId={} errorCode={} fieldCount={}",
                OpsErrorMapper.resolveRequestId(request), ErrorCode.INVALID_PARAM.getCode(), fieldErrors.size());
        return OpsErrorMapper.toValidationResponse(fieldErrors, request);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<OpsErrorResponse> handleTypeMismatch(
            MethodArgumentTypeMismatchException exception,
            HttpServletRequest request) {
        String field = exception.getName() == null || exception.getName().isBlank()
                ? "parameter"
                : exception.getName();
        log.debug("event=ops_type_mismatch requestId={} errorCode={} field={}",
                OpsErrorMapper.resolveRequestId(request), ErrorCode.INVALID_PARAM.getCode(), field);
        return OpsErrorMapper.toValidationResponse(
                List.of(new OpsErrorResponse.FieldError(field, "TYPE_MISMATCH")), request);
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<OpsErrorResponse> handleMissingParam(
            MissingServletRequestParameterException exception,
            HttpServletRequest request) {
        String field = exception.getParameterName() == null || exception.getParameterName().isBlank()
                ? "parameter"
                : exception.getParameterName();
        log.debug("event=ops_missing_param requestId={} errorCode={} field={}",
                OpsErrorMapper.resolveRequestId(request), ErrorCode.INVALID_PARAM.getCode(), field);
        return OpsErrorMapper.toValidationResponse(
                List.of(new OpsErrorResponse.FieldError(field, "REQUIRED")), request);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, IllegalArgumentException.class})
    public ResponseEntity<OpsErrorResponse> handleInvalidInput(
            Exception exception,
            HttpServletRequest request) {
        log.debug("event=ops_invalid_input requestId={} errorCode={}",
                OpsErrorMapper.resolveRequestId(request), ErrorCode.INVALID_PARAM.getCode());
        return OpsErrorMapper.toResponse(HttpStatus.BAD_REQUEST, ErrorCode.INVALID_PARAM, request);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<OpsErrorResponse> handleUnexpected(
            Exception exception,
            HttpServletRequest request) {
        String requestId = OpsErrorMapper.resolveRequestId(request);
        log.error("event=ops_unhandled_exception requestId={} errorCode={} exception={}",
                requestId, ErrorCode.INTERNAL_ERROR.getCode(), exception.getClass().getSimpleName(),
                SafeLogSanitizer.sanitizeThrowable(exception));
        return OpsErrorMapper.toResponse(HttpStatus.INTERNAL_SERVER_ERROR, ErrorCode.INTERNAL_ERROR, request);
    }

    private static List<OpsErrorResponse.FieldError> toFieldErrors(List<FieldError> fieldErrors) {
        List<OpsErrorResponse.FieldError> result = new ArrayList<>(fieldErrors.size());
        for (FieldError fieldError : fieldErrors) {
            result.add(new OpsErrorResponse.FieldError(
                    fieldError.getField(),
                    OpsErrorMapper.resolveFieldErrorCode(fieldError)));
        }
        return result;
    }
}
