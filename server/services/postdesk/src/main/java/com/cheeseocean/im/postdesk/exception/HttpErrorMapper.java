package com.cheeseocean.im.postdesk.exception;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.core.i18n.ErrorMessageResolver;
import com.cheeseocean.im.common.core.util.ObjectMapperFactory;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.FieldError;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * HTTP 错误出口统一映射与序列化入口。
 *
 * <p>负责将领域 {@link ErrorCode} 映射为契约 HTTP 状态码、通过 {@link ErrorMessageResolver}
 * 填充安全英文默认提示，并在入口边界解析或生成受限字符集与长度的关联 ID。</p>
 *
 * @author xxxcrel
 */
public final class HttpErrorMapper {

    /** 请求关联 ID HTTP 头名称。 */
    public static final String REQUEST_ID_HEADER = "X-Request-Id";

    /** 缓存在当前请求上下文中的关联 ID 属性键。 */
    public static final String REQUEST_ID_ATTRIBUTE = HttpErrorMapper.class.getName() + ".REQUEST_ID";

    private static final int MAX_REQUEST_ID_LENGTH = 64;
    private static final Pattern SAFE_REQUEST_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._:-]{1,64}$");
    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.createDefaultMapper();

    private HttpErrorMapper() {
    }

    /**
     * 归一化失败错误码；空值或 {@link ErrorCode#SUCCESS} 统一回退为 {@link ErrorCode#INTERNAL_ERROR}。
     */
    public static ErrorCode normalizeErrorCode(ErrorCode errorCode) {
        if (errorCode == null || errorCode == ErrorCode.SUCCESS) {
            return ErrorCode.INTERNAL_ERROR;
        }
        return errorCode;
    }

    /**
     * 按契约表将公共业务码映射为 HTTP 状态码。
     */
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

    /**
     * 优先从当前请求上下文或 {@code X-Request-Id} 请求头提取合法关联 ID，缺失或非法时生成新关联 ID。
     */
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

    /**
     * 构造标准 HTTP 错误响应实体。
     */
    public static ResponseEntity<ApiErrorResponse> toResponse(ErrorCode errorCode, HttpServletRequest request) {
        ErrorCode effective = normalizeErrorCode(errorCode);
        String requestId = resolveRequestId(request);
        String message = ErrorMessageResolver.defaultResolver().resolve(effective);
        ApiErrorResponse body = new ApiErrorResponse(effective.getCode(), message, requestId);
        return ResponseEntity.status(mapStatus(effective))
                .header(REQUEST_ID_HEADER, requestId)
                .body(body);
    }

    /**
     * 构造校验/绑定/类型转换失败的 400 响应实体。
     */
    public static ResponseEntity<ApiErrorResponse> toValidationResponse(
            List<ApiErrorResponse.FieldError> fieldErrors,
            HttpServletRequest request) {
        String requestId = resolveRequestId(request);
        String message = ErrorMessageResolver.defaultResolver().resolve(ErrorCode.INVALID_PARAM);
        List<ApiErrorResponse.FieldError> safeFields =
                (fieldErrors == null || fieldErrors.isEmpty()) ? null : List.copyOf(fieldErrors);
        ApiErrorResponse body = new ApiErrorResponse(
                ErrorCode.INVALID_PARAM.getCode(),
                message,
                requestId,
                safeFields);
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .header(REQUEST_ID_HEADER, requestId)
                .body(body);
    }

    /**
     * 供 Servlet Filter 与 Interceptor 共用的标准 JSON 错误写出方法。
     */
    public static void writeJsonResponse(
            HttpServletRequest request,
            HttpServletResponse response,
            ErrorCode errorCode) throws IOException {
        ErrorCode effective = normalizeErrorCode(errorCode);
        String requestId = resolveRequestId(request);
        String message = ErrorMessageResolver.defaultResolver().resolve(effective);
        ApiErrorResponse body = new ApiErrorResponse(effective.getCode(), message, requestId);
        response.setStatus(mapStatus(effective).value());
        response.setHeader(REQUEST_ID_HEADER, requestId);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(OBJECT_MAPPER.writeValueAsString(body));
    }

    /**
     * 将 Spring {@link FieldError} 归类为稳定字段错误原因标识。
     */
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
        return "req-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }
}
