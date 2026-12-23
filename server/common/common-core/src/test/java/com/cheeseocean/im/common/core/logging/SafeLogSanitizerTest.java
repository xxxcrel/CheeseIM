package com.cheeseocean.im.common.core.logging;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import org.junit.jupiter.api.Test;

import java.io.PrintWriter;
import java.io.StringWriter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证 {@link SafeLogSanitizer} 对敏感异常链、签名 URL、令牌与控制字符的脱敏语义。
 *
 * @author xxxcrel
 */
class SafeLogSanitizerTest {

    @Test
    void sanitizeThrowableShouldStripNestedAndSuppressedMessagesWhileKeepingStackFrames() {
        IllegalStateException root = new IllegalStateException(
                "https://s3.internal/bucket/obj?X-Amz-Signature=SECRET_SIG_MARKER");
        RuntimeException outer = new RuntimeException("SENSITIVE_OUTER_MARKER", root);
        outer.addSuppressed(new IllegalArgumentException("SENSITIVE_SUPPRESSED_MARKER"));

        Throwable sanitized = SafeLogSanitizer.sanitizeThrowable(outer);
        assertNotNull(sanitized);

        StringWriter sw = new StringWriter();
        sanitized.printStackTrace(new PrintWriter(sw));
        String trace = sw.toString();

        assertFalse(trace.contains("SECRET_SIG_MARKER"));
        assertFalse(trace.contains("SENSITIVE_OUTER_MARKER"));
        assertFalse(trace.contains("SENSITIVE_SUPPRESSED_MARKER"));
        assertTrue(trace.contains("java.lang.RuntimeException"));
        assertTrue(trace.contains("java.lang.IllegalStateException"));
        assertTrue(trace.contains("java.lang.IllegalArgumentException"));
        assertTrue(trace.contains("SafeLogSanitizerTest"));
    }

    @Test
    void sanitizeThrowableShouldPreserveBusinessErrorCodeWithoutRawMessage() {
        BusinessException be = new BusinessException(ErrorCode.MEDIA_STORAGE_ERROR, "SENSITIVE_DB_PASSWORD");
        Throwable sanitized = SafeLogSanitizer.sanitizeThrowable(be);
        assertNotNull(sanitized);
        assertTrue(sanitized.getMessage().contains("1306"));
        assertFalse(sanitized.getMessage().contains("SENSITIVE_DB_PASSWORD"));
        assertEquals("BusinessException(errorCode=1306)", SafeLogSanitizer.exceptionSummary(be));
    }

    @Test
    void sanitizeUrlAndTokenShouldRedactCredentialsAndQueryParams() {
        assertEquals("https://***@minio.local/media/1?[redacted]",
                SafeLogSanitizer.sanitizeUrl("https://ak:sk@minio.local/media/1?X-Amz-Signature=secret#frag"));
        assertEquals("tok_12***7890", SafeLogSanitizer.maskToken("tok_1234567890"));
        assertEquals("***", SafeLogSanitizer.maskToken("short"));
        assertEquals("cheese_im:token_active_time:tok_12***7890",
                SafeLogSanitizer.maskPrefixedToken(
                        "cheese_im:token_active_time:tok_1234567890",
                        "cheese_im:token_active_time:"));
        assertEquals("req_123_abc", SafeLogSanitizer.sanitizeIdentifier("req\r123\nabc"));
    }
}
