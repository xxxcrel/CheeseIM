package com.cheeseocean.im.common.core.i18n;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import org.junit.jupiter.api.Test;

import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 基础英文错误提示解析器单元测试。
 *
 * @author xxxcrel
 */
class ErrorMessageResolverTest {

    @Test
    void everyErrorCodeShouldHaveNonBlankEnglishMessageInProperties() {
        ErrorMessageResolver resolver = ErrorMessageResolver.defaultResolver();
        for (ErrorCode errorCode : ErrorCode.values()) {
            assertTrue(resolver.hasMessage(errorCode), () -> "Missing i18n message for " + errorCode.name());
            String resolved = resolver.resolve(errorCode);
            assertNotNull(resolved);
            assertFalse(resolved.isBlank(), () -> "Blank i18n message for " + errorCode.name());
            assertEquals(resolved, resolver.resolve(errorCode.getCode()));
        }
    }

    @Test
    void resolverShouldIgnoreJvmDefaultLocale() {
        Locale originalLocale = Locale.getDefault();
        try {
            Locale.setDefault(Locale.SIMPLIFIED_CHINESE);
            ErrorMessageResolver resolver = new ErrorMessageResolver();
            assertEquals("Invalid request parameters.", resolver.resolve(ErrorCode.INVALID_PARAM));
            assertEquals("Internal server error.", resolver.resolve(ErrorCode.INTERNAL_ERROR));
        } finally {
            Locale.setDefault(originalLocale);
        }
    }

    @Test
    void resolverShouldFallbackSafelyOnUnknownCodeNullAndMissingKey() {
        ErrorMessageResolver partialResolver = new ErrorMessageResolver(Map.of(
                ErrorCode.INVALID_PARAM.name(), "Invalid request parameters."
        ));

        assertEquals(ErrorMessageResolver.DEFAULT_INTERNAL_MESSAGE, partialResolver.resolve((ErrorCode) null));
        assertEquals(ErrorMessageResolver.DEFAULT_INTERNAL_MESSAGE, partialResolver.resolve(ErrorCode.INTERNAL_ERROR));
        assertEquals(ErrorMessageResolver.DEFAULT_REQUEST_FAILED_MESSAGE, partialResolver.resolve(ErrorCode.ACCESS_DENIED));
        assertEquals(ErrorMessageResolver.DEFAULT_REQUEST_FAILED_MESSAGE, partialResolver.resolve(999999));
        assertEquals("Invalid request parameters.", partialResolver.resolve(ErrorCode.INVALID_PARAM.getCode()));
    }
}
