package com.cheeseocean.im.common.core.logging;

import com.cheeseocean.im.common.api.exception.BusinessException;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * 服务端日志脱敏与安全异常包装工具。
 *
 * <p>用于屏蔽不可信 {@link Throwable#getMessage()} 原文、签名 URL 查询参数、设备/访问令牌及控制字符，
 * 在保留异常类型、调用栈与嵌套因果链的同时防止敏感数据进入日志和跨进程错误详情。</p>
 *
 * @author xxxcrel
 */
public final class SafeLogSanitizer {

    private static final int MAX_CAUSE_DEPTH = 16;

    private SafeLogSanitizer() {
    }

    /**
     * 对设备 Token 或凭据做首尾保留脱敏，长度不足 10 时统一返回 {@code ***}。
     */
    public static String maskToken(String token) {
        if (token == null || token.length() < 10) {
            return "***";
        }
        return token.substring(0, 6) + "***" + token.substring(token.length() - 4);
    }

    /**
     * 对带固定前缀的 Redis Token 键脱敏，避免键名泄露原始设备 Token。
     */
    public static String maskPrefixedToken(String key, String prefix) {
        if (key == null || key.isBlank()) {
            return "***";
        }
        if (prefix != null && key.startsWith(prefix)) {
            return prefix + maskToken(key.substring(prefix.length()));
        }
        return maskToken(key);
    }

    /**
     * 清理标识符中的换行与控制字符，防止日志伪造。
     */
    public static String sanitizeIdentifier(String value) {
        if (value == null) {
            return "null";
        }
        return value.replaceAll("[\\r\\n\\t\\p{Cntrl}]", "_");
    }

    /**
     * 剥离 URL 中的查询参数、片段与 userinfo 凭据，仅保留协议、主机与路径。
     */
    public static String sanitizeUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return "";
        }
        String sanitized = rawUrl.trim();
        int schemeIdx = sanitized.indexOf("://");
        if (schemeIdx >= 0) {
            int authorityStart = schemeIdx + 3;
            int pathStart = sanitized.indexOf('/', authorityStart);
            int queryStart = sanitized.indexOf('?', authorityStart);
            int authorityEnd = pathStart >= 0
                    ? pathStart
                    : (queryStart >= 0 ? queryStart : sanitized.length());
            int atIdx = sanitized.indexOf('@', authorityStart);
            if (atIdx >= 0 && atIdx < authorityEnd) {
                sanitized = sanitized.substring(0, authorityStart) + "***@" + sanitized.substring(atIdx + 1);
            }
        }
        int queryIdx = sanitized.indexOf('?');
        if (queryIdx >= 0) {
            sanitized = sanitized.substring(0, queryIdx) + "?[redacted]";
        }
        int fragmentIdx = sanitized.indexOf('#');
        if (fragmentIdx >= 0) {
            sanitized = sanitized.substring(0, fragmentIdx);
        }
        return sanitizeIdentifier(sanitized);
    }

    /**
     * 生成不含异常原文的安全异常摘要；{@link BusinessException} 附带稳定数字错误码。
     */
    public static String exceptionSummary(Throwable throwable) {
        if (throwable == null) {
            return "unknown";
        }
        if (throwable instanceof BusinessException businessException && businessException.getErrorCode() != null) {
            return throwable.getClass().getSimpleName()
                    + "(errorCode=" + businessException.getErrorCode().getCode() + ")";
        }
        return throwable.getClass().getSimpleName();
    }

    /**
     * 构造保留异常类型、栈帧与嵌套因果链，但清除全部节点原始 {@code getMessage()} 的安全异常对象。
     */
    public static Throwable sanitizeThrowable(Throwable throwable) {
        if (throwable == null) {
            return null;
        }
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        return sanitizeNode(throwable, visited, 0);
    }

    private static Throwable sanitizeNode(Throwable original, Set<Throwable> visited, int depth) {
        if (original == null || depth >= MAX_CAUSE_DEPTH || !visited.add(original)) {
            return null;
        }
        if (original instanceof SanitizedThrowable) {
            return original;
        }
        Throwable cause = sanitizeNode(original.getCause(), visited, depth + 1);
        SanitizedThrowable sanitized = new SanitizedThrowable(buildSafeMessage(original), cause);
        sanitized.setStackTrace(original.getStackTrace());
        for (Throwable suppressed : original.getSuppressed()) {
            Throwable safeSuppressed = sanitizeNode(suppressed, visited, depth + 1);
            if (safeSuppressed != null) {
                sanitized.addSuppressed(safeSuppressed);
            }
        }
        return sanitized;
    }

    private static String buildSafeMessage(Throwable original) {
        if (original instanceof BusinessException businessException && businessException.getErrorCode() != null) {
            return original.getClass().getName() + " [errorCode=" + businessException.getErrorCode().getCode() + "]";
        }
        return original.getClass().getName();
    }

    private static final class SanitizedThrowable extends Throwable {

        private SanitizedThrowable(String safeMessage, Throwable cause) {
            super(safeMessage, cause, true, true);
        }

        @Override
        public synchronized Throwable fillInStackTrace() {
            return this;
        }

        @Override
        public String toString() {
            return getMessage();
        }
    }
}
