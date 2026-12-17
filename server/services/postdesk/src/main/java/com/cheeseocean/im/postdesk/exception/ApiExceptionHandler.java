package com.cheeseocean.im.postdesk.exception;

import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.HashMap;
import java.util.Map;

/**
 * API Server 统一异常处理，按接口契约映射 HTTP 状态码与业务错误码。
 *
 * @author xxxcrel
 */
@RestControllerAdvice(basePackages = "com.cheeseocean.im.postdesk.controller")
public class ApiExceptionHandler {

    private static final Logger log = CommonLoggers.POSTDESK;

    /**
     * 处理需要保留既有业务错误码的非法状态异常。
     */
    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, Object>> handleIllegalState(
            IllegalStateException e,
            HttpServletRequest request) {
        String path = request.getRequestURI();
        if (path.startsWith("/api/auth")) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(Map.of("code", 40001, "message", e.getMessage()));
        }
        if (path.startsWith("/api/im/ws-ticket")) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("code", 40101, "message", e.getMessage()));
        }
        if (path.startsWith("/api/im/user/settings")) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("code", 40100, "message", e.getMessage()));
        }
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of("code", 40002, "message", e.getMessage()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> handleIllegalArgument(IllegalArgumentException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of("code", 40001, "message", e.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> handleValidationException(
            MethodArgumentNotValidException e,
            HttpServletRequest request) {
        log.warn("参数验证失败: {}", e.getMessage());
        Map<String, Object> error = new HashMap<>();
        error.put("success", false);
        error.put("errorCode", "VALIDATION_ERROR");
        error.put("errorMessage", "参数验证失败");
        error.put("timestamp", System.currentTimeMillis());
        error.put("path", request.getRequestURI());
        error.put("fieldErrors", fieldErrors(e.getBindingResult().getFieldErrors()));
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(error);
    }

    @ExceptionHandler(BindException.class)
    public ResponseEntity<Map<String, Object>> handleBindException(BindException e, HttpServletRequest request) {
        log.warn("参数绑定失败: {}", e.getMessage());
        Map<String, Object> error = new HashMap<>();
        error.put("success", false);
        error.put("errorCode", "BIND_ERROR");
        error.put("errorMessage", "参数绑定失败");
        error.put("timestamp", System.currentTimeMillis());
        error.put("path", request.getRequestURI());
        error.put("fieldErrors", fieldErrors(e.getBindingResult().getFieldErrors()));
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(error);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Map<String, Object>> handleTypeMismatchException(
            MethodArgumentTypeMismatchException e,
            HttpServletRequest request) {
        String requiredType = e.getRequiredType() == null ? "unknown" : e.getRequiredType().getSimpleName();
        log.warn("参数类型不匹配: parameter={}, value={}, requiredType={}", e.getName(), e.getValue(), requiredType);
        Map<String, Object> error = new HashMap<>();
        error.put("success", false);
        error.put("errorCode", "TYPE_MISMATCH");
        error.put("errorMessage", String.format("参数 '%s' 类型不匹配，期望类型: %s", e.getName(), requiredType));
        error.put("timestamp", System.currentTimeMillis());
        error.put("path", request.getRequestURI());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(error);
    }

    @ExceptionHandler(NullPointerException.class)
    public ResponseEntity<Map<String, Object>> handleNullPointerException(
            NullPointerException e,
            HttpServletRequest request) {
        log.error("空指针异常: {}", request.getRequestURI(), e);
        Map<String, Object> error = new HashMap<>();
        error.put("success", false);
        error.put("errorCode", "NULL_POINTER");
        error.put("errorMessage", "系统内部错误");
        error.put("timestamp", System.currentTimeMillis());
        error.put("path", request.getRequestURI());
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(error);
    }

    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<Map<String, Object>> handleRuntimeException(
            RuntimeException e,
            HttpServletRequest request) {
        log.error("运行时异常: {}", request.getRequestURI(), e);
        Map<String, Object> error = new HashMap<>();
        error.put("success", false);
        error.put("errorCode", "RUNTIME_ERROR");
        error.put("errorMessage", "系统运行时错误");
        error.put("timestamp", System.currentTimeMillis());
        error.put("path", request.getRequestURI());
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(error);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleException(Exception e, HttpServletRequest request) {
        log.error("未知异常: {}", request.getRequestURI(), e);
        Map<String, Object> error = new HashMap<>();
        error.put("success", false);
        error.put("errorCode", "UNKNOWN_ERROR");
        error.put("errorMessage", "系统未知错误");
        error.put("timestamp", System.currentTimeMillis());
        error.put("path", request.getRequestURI());
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(error);
    }

    private Map<String, String> fieldErrors(Iterable<FieldError> fieldErrors) {
        Map<String, String> errors = new HashMap<>();
        for (FieldError fieldError : fieldErrors) {
            errors.put(fieldError.getField(), fieldError.getDefaultMessage());
        }
        return errors;
    }

    /**
     * 认证失败统一返回 401。
     */
    @ExceptionHandler(ApiAuthenticationException.class)
    public ResponseEntity<Map<String, Object>> handleAuthentication(ApiAuthenticationException exception) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(Map.of("code", 40100, "message", exception.getMessage()));
    }

    /**
     * 跨模块身份认证失败统一返回稳定业务码，避免泄露禁用、签名或重放的具体原因。
     */
    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<Map<String, Object>> handleBusinessException(BusinessException exception) {
        ErrorCode errorCode = exception.getErrorCode();
        HttpStatus status = switch (errorCode) {
            case AUTHENTICATION_FAILED, TOKEN_INVALID -> HttpStatus.UNAUTHORIZED;
            case CONVERSATION_ACCESS_DENIED, USER_BANNED, MEDIA_ACCESS_DENIED,
                    GROUP_PERMISSION_DENIED, GROUP_NOT_MEMBER -> HttpStatus.FORBIDDEN;
            case MEDIA_NOT_FOUND, MEDIA_UPLOAD_SESSION_NOT_FOUND, GROUP_NOT_FOUND, USER_NOT_FOUND ->
                    HttpStatus.NOT_FOUND;
            case MEDIA_UNAVAILABLE, MESSAGE_IN_PROGRESS, GROUP_UNAVAILABLE -> HttpStatus.CONFLICT;
            case MEDIA_FILE_TOO_LARGE -> HttpStatus.CONTENT_TOO_LARGE;
            case MEDIA_STORAGE_ERROR -> HttpStatus.SERVICE_UNAVAILABLE;
            default -> HttpStatus.BAD_REQUEST;
        };
        String message = (exception.getMessage() != null && !exception.getMessage().isBlank())
                ? exception.getMessage()
                : errorCode.getDesc();
        return ResponseEntity.status(status)
                .body(Map.of("code", errorCode.getCode(), "message", message));
    }

    /**
     * 已认证主体越权操作统一返回 403。
     */
    @ExceptionHandler(ApiAuthorizationException.class)
    public ResponseEntity<Map<String, Object>> handleAuthorization(ApiAuthorizationException exception) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(Map.of("code", 40300, "message", exception.getMessage()));
    }
}
