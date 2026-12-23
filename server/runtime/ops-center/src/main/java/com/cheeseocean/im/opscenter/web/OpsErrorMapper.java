package com.cheeseocean.im.opscenter.web;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.core.i18n.ErrorMessageResolver;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.FieldError;

import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 运维管理端 HTTP 错误映射与安全审计摘要工具。
 *
 * @author xxxcrel
 */
public final class OpsErrorMapper {

    /** 请求关联 ID HTTP 头名称。 */
    public static final String REQUEST_ID_HEADER = "X-Request-Id";

    /** 缓存在当前请求上下文中的关联 ID 属性键。 */
    public static final String REQUEST_ID_ATTRIBUTE = OpsErrorMapper.class.getName() + ".REQUEST_ID";

    private static final int MAX_REQUEST_ID_LENGTH = 64;
    private static final Pattern SAFE_REQUEST_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._:-]{1,64}$");

    private OpsErrorMapper() {
    }

    public static ErrorCode normalizeErrorCode(ErrorCode errorCode) {
        if (errorCode == null || errorCode == ErrorCode.SUCCESS) {
            return ErrorCode.INTERNAL_ERROR;
        }
        return errorCode;
    }

    public static HttpStatus mapStatus(ErrorCode errorCode) {
        ErrorCode effective = normalizeErrorCode(errorCode);
        return switch (effective) {
            case INVALID_PARAM, MEDIA_UPLOAD_INVALID -> HttpStatus.BAD_REQUEST;
            case TOKEN_INVALID, AUTHENTICATION_FAILED, CONNECTION_NOT_AUTHENTICATED -> HttpStatus.UNAUTHORIZED;
            case MSG_SEND_FAILED, USER_BANNED, MSG_CONTENT_BLOCKED, ACCESS_DENIED,
                    GROUP_NOT_MEMBER, GROUP_MEMBER_MUTED, GROUP_PERMISSION_DENIED,
                    CONVERSATION_ACCESS_DENIED, MEDIA_ACCESS_DENIED, MESSAGE_REVOKE_FORBIDDEN -> HttpStatus.FORBIDDEN;
            case USER_NOT_FOUND, GROUP_NOT_FOUND, MEDIA_NOT_FOUND,
                    MEDIA_UPLOAD_SESSION_NOT_FOUND, MESSAGE_NOT_FOUND -> HttpStatus.NOT_FOUND;
            case IDEMPOTENCY_CONFLICT, MESSAGE_IN_PROGRESS, REQUEST_ALREADY_SUBMITTED,
                    GROUP_UNAVAILABLE, MEDIA_UNAVAILABLE,
                    MESSAGE_REVOKE_WINDOW_EXPIRED, MESSAGE_MUTATION_CONFLICT -> HttpStatus.CONFLICT;
            case MEDIA_FILE_TOO_LARGE, FRAME_TOO_LARGE -> HttpStatus.CONTENT_TOO_LARGE;
            case RATE_LIMITED -> HttpStatus.TOO_MANY_REQUESTS;
            case MEDIA_STORAGE_ERROR, NODE_DRAINING,
                    SERVICE_MAINTENANCE, SERVICE_UNAVAILABLE -> HttpStatus.SERVICE_UNAVAILABLE;
            case INTERNAL_ERROR, SUCCESS -> HttpStatus.INTERNAL_SERVER_ERROR;
        };
    }

    public static ErrorCode mapStatusCodeToErrorCode(HttpStatusCode statusCode) {
        if (statusCode == null) {
            return ErrorCode.INTERNAL_ERROR;
        }
        return switch (statusCode.value()) {
            case 400 -> ErrorCode.INVALID_PARAM;
            case 401 -> ErrorCode.AUTHENTICATION_FAILED;
            case 403 -> ErrorCode.ACCESS_DENIED;
            case 404 -> ErrorCode.INVALID_PARAM;
            case 409 -> ErrorCode.REQUEST_ALREADY_SUBMITTED;
            case 413 -> ErrorCode.FRAME_TOO_LARGE;
            case 429 -> ErrorCode.RATE_LIMITED;
            case 501, 502, 503, 504 -> ErrorCode.SERVICE_UNAVAILABLE;
            default -> ErrorCode.INTERNAL_ERROR;
        };
    }

    public static String resolveRequestId(HttpServletRequest request) {
        if (request != null) {
            Object cached = request.getAttribute(REQUEST_ID_ATTRIBUTE);
            if (cached instanceof String cachedId && isSafeRequestId(cachedId)) {
                return cachedId;
            }
            String incoming = request.getHeader(REQUEST_ID_HEADER);
            if (incoming != null) {
                String trimmed = incoming.trim();
                if (isSafeRequestId(trimmed)) {
                    request.setAttribute(REQUEST_ID_ATTRIBUTE, trimmed);
                    return trimmed;
                }
            }
            String generated = generateRequestId();
            request.setAttribute(REQUEST_ID_ATTRIBUTE, generated);
            return generated;
        }
        return generateRequestId();
    }

    public static ResponseEntity<OpsErrorResponse> toResponse(
            HttpStatusCode status,
            ErrorCode errorCode,
            HttpServletRequest request) {
        ErrorCode effective = normalizeErrorCode(errorCode);
        HttpStatusCode effectiveStatus = status != null ? status : mapStatus(effective);
        String requestId = resolveRequestId(request);
        String message = ErrorMessageResolver.defaultResolver().resolve(effective);
        OpsErrorResponse body = new OpsErrorResponse(effective.getCode(), message, requestId);
        return ResponseEntity.status(effectiveStatus)
                .header(REQUEST_ID_HEADER, requestId)
                .body(body);
    }

    public static ResponseEntity<OpsErrorResponse> toValidationResponse(
            List<OpsErrorResponse.FieldError> fieldErrors,
            HttpServletRequest request) {
        String requestId = resolveRequestId(request);
        String message = ErrorMessageResolver.defaultResolver().resolve(ErrorCode.INVALID_PARAM);
        List<OpsErrorResponse.FieldError> safeFields =
                (fieldErrors == null || fieldErrors.isEmpty()) ? null : List.copyOf(fieldErrors);
        OpsErrorResponse body = new OpsErrorResponse(
                ErrorCode.INVALID_PARAM.getCode(),
                message,
                requestId,
                safeFields);
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .header(REQUEST_ID_HEADER, requestId)
                .body(body);
    }

    /**
     * 生成不含底层异常原文的安全审计失败摘要。
     */
    public static String safeFailureSummary(ErrorCode errorCode, Throwable ex) {
        ErrorCode effective = normalizeErrorCode(errorCode);
        if (ex == null) {
            return effective.name();
        }
        return effective.name() + " (" + ex.getClass().getSimpleName() + ")";
    }

    public static String resolveFieldErrorCode(FieldError fieldError) {
        if (fieldError == null) {
            return "INVALID";
        }
        String code = fieldError.getCode();
        if (isTypeMismatchCode(code)) {
            return "TYPE_MISMATCH";
        }
        String[] codes = fieldError.getCodes();
        if (codes != null) {
            for (String candidate : codes) {
                if (isTypeMismatchCode(candidate)) {
                    return "TYPE_MISMATCH";
                }
            }
        }
        if ("NotNull".equals(code) || "NotBlank".equals(code) || "NotEmpty".equals(code)) {
            return "REQUIRED";
        }
        if ("Min".equals(code) || "Max".equals(code) || "Range".equals(code) || "Size".equals(code)
                || "DecimalMin".equals(code) || "DecimalMax".equals(code)
                || "Positive".equals(code) || "PositiveOrZero".equals(code)
                || "Negative".equals(code) || "NegativeOrZero".equals(code)) {
            return "OUT_OF_RANGE";
        }
        return "INVALID";
    }

    private static boolean isTypeMismatchCode(String code) {
        return code != null && ("typeMismatch".equals(code) || code.startsWith("typeMismatch."));
    }

    private static boolean isSafeRequestId(String value) {
        return value != null
                && !value.isEmpty()
                && value.length() <= MAX_REQUEST_ID_LENGTH
                && SAFE_REQUEST_ID_PATTERN.matcher(value).matches();
    }

    private static String generateRequestId() {
        return "ops-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }
}
