package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.core.i18n.ErrorMessageResolver;
import com.google.protobuf.InvalidProtocolBufferException;

import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;

/**
 * 网关协议错误统一映射入口。
 *
 * <p>集中完成异常到 {@link ErrorCode} 的归一化、{@link ErrorMessageResolver} 安全英文文案填充、
 * {@link ServerEnvelope#error(String, int, String)} 构造以及 {@link MessageHandler.HandleResult} 包装，
 * 避免处理器或通道层散落 HTTP 状态数字、中文硬编码或 {@code getMessage()} 透传。</p>
 *
 * @author xxxcrel
 */
public final class GatewayErrorMapper {

    private GatewayErrorMapper() {
    }

    /**
     * 归一化错误枚举，禁止向错误响应写入 {@code null} 或 {@link ErrorCode#SUCCESS}。
     */
    public static ErrorCode normalizeErrorCode(ErrorCode errorCode) {
        if (errorCode == null || errorCode == ErrorCode.SUCCESS) {
            return ErrorCode.INTERNAL_ERROR;
        }
        return errorCode;
    }

    /**
     * 将内部或下游返回的数字错误码归一化为公共 {@link ErrorCode}；未知或非正数统一映射为 {@link ErrorCode#INTERNAL_ERROR}。
     */
    public static ErrorCode normalizeErrorCode(int rawCode) {
        if (rawCode <= 0) {
            return ErrorCode.INTERNAL_ERROR;
        }
        return ErrorCode.findByCode(rawCode)
                .filter(code -> code != ErrorCode.SUCCESS)
                .orElse(ErrorCode.INTERNAL_ERROR);
    }

    /**
     * 归一化网关响应关联 ID；协议解码前无法提取时不伪造占位符请求 ID。
     */
    public static String normalizeRequestId(String requestId) {
        if (requestId == null || requestId.isBlank()) {
            return null;
        }
        return requestId;
    }

    /**
     * 将异常归类为稳定公共 {@link ErrorCode}。
     */
    public static ErrorCode mapException(Throwable throwable) {
        Throwable current = unwrap(throwable);
        if (current instanceof BusinessException businessException) {
            return normalizeErrorCode(businessException.getErrorCode());
        }
        if (current instanceof InvalidProtocolBufferException || current instanceof IllegalArgumentException) {
            return ErrorCode.INVALID_PARAM;
        }
        if (current instanceof RejectedExecutionException) {
            return ErrorCode.SERVICE_UNAVAILABLE;
        }
        return ErrorCode.INTERNAL_ERROR;
    }

    /**
     * 构造仅包含公共数字码与安全英文默认文案的 {@link ServerEnvelope}。
     */
    public static ServerEnvelope toErrorEnvelope(String requestId, ErrorCode errorCode) {
        ErrorCode effective = normalizeErrorCode(errorCode);
        String message = ErrorMessageResolver.defaultResolver().resolve(effective);
        return ServerEnvelope.error(normalizeRequestId(requestId), effective.getCode(), message);
    }

    /**
     * 构造不关闭连接的业务拒绝 {@link MessageHandler.HandleResult}。
     */
    public static MessageHandler.HandleResult failure(String requestId, ErrorCode errorCode) {
        ErrorCode effective = normalizeErrorCode(errorCode);
        String message = ErrorMessageResolver.defaultResolver().resolve(effective);
        return MessageHandler.HandleResult.failure(
                message,
                ServerEnvelope.error(normalizeRequestId(requestId), effective.getCode(), message));
    }

    /**
     * 根据下游数字错误码构造不关闭连接的 {@link MessageHandler.HandleResult}。
     */
    public static MessageHandler.HandleResult failure(String requestId, int rawErrorCode) {
        return failure(requestId, normalizeErrorCode(rawErrorCode));
    }

    /**
     * 构造关闭连接的拒绝 {@link MessageHandler.HandleResult}。
     */
    public static MessageHandler.HandleResult failureAndClose(String requestId, ErrorCode errorCode) {
        ErrorCode effective = normalizeErrorCode(errorCode);
        String message = ErrorMessageResolver.defaultResolver().resolve(effective);
        return MessageHandler.HandleResult.failureAndClose(
                message,
                ServerEnvelope.error(normalizeRequestId(requestId), effective.getCode(), message));
    }

    /**
     * 将会话校验异常转换为网关处理结果；未认证命令不关闭连接，已认证连接会话失效或被封禁时关闭连接。
     */
    public static MessageHandler.HandleResult sessionFailure(String requestId, Throwable throwable) {
        ErrorCode code = mapException(throwable);
        if (code == ErrorCode.CONNECTION_NOT_AUTHENTICATED) {
            return failure(requestId, code);
        }
        return failureAndClose(requestId, code);
    }

    /**
     * 剥离异步包装异常（{@link CompletionException} / {@link ExecutionException}）以定位根因。
     */
    static Throwable unwrap(Throwable throwable) {
        Throwable current = throwable;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }
}
