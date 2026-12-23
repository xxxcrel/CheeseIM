package com.cheeseocean.im.common.core.i18n;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 服务端展示文案基础英文资源解析器单元测试。
 *
 * @author xxxcrel
 */
class DisplayMessageResolverTest {

    private static final Pattern CJK_PATTERN = Pattern.compile("[\\u4e00-\\u9fff]");

    private static final List<String> ALL_DISPLAY_KEYS = List.of(
            DisplayMessageResolver.KEY_PREVIEW_SYSTEM,
            DisplayMessageResolver.KEY_PREVIEW_REVOKE_SELF,
            DisplayMessageResolver.KEY_PREVIEW_REVOKE_PEER,
            DisplayMessageResolver.KEY_PREVIEW_IMAGE,
            DisplayMessageResolver.KEY_PREVIEW_VOICE,
            DisplayMessageResolver.KEY_PREVIEW_VIDEO,
            DisplayMessageResolver.KEY_PREVIEW_FILE,
            DisplayMessageResolver.KEY_PREVIEW_LOCATION,
            DisplayMessageResolver.KEY_PUSH_TITLE_SYSTEM,
            DisplayMessageResolver.KEY_PUSH_TITLE_NEW_MESSAGE,
            DisplayMessageResolver.KEY_PUSH_TITLE_GROUP_MESSAGE,
            DisplayMessageResolver.KEY_PUSH_CONTENT_SYSTEM,
            DisplayMessageResolver.KEY_GATEWAY_CONNECTED,
            DisplayMessageResolver.KEY_GATEWAY_KICKED_OTHER_DEVICE
    );

    @Test
    void everyDisplayKeyShouldHaveNonBlankEnglishValueInProperties() {
        DisplayMessageResolver resolver = DisplayMessageResolver.defaultResolver();
        for (String key : ALL_DISPLAY_KEYS) {
            assertTrue(resolver.hasKey(key), () -> "Missing display i18n key: " + key);
            String resolved = resolver.resolve(key, "__MISSING__");
            assertNotNull(resolved);
            assertFalse(resolved.isBlank(), () -> "Blank display i18n value for key: " + key);
            assertFalse("__MISSING__".equals(resolved), () -> "Fallback returned for key: " + key);
            assertFalse(CJK_PATTERN.matcher(resolved).find(),
                    () -> "Unexpected CJK characters in display.properties for key " + key + ": " + resolved);
        }
    }

    @Test
    void resolverShouldIgnoreJvmDefaultLocale() {
        Locale originalLocale = Locale.getDefault();
        try {
            Locale.setDefault(Locale.SIMPLIFIED_CHINESE);
            DisplayMessageResolver resolver = new DisplayMessageResolver();
            assertEquals("System notification",
                    resolver.resolve(DisplayMessageResolver.KEY_PREVIEW_SYSTEM, "fallback"));
            assertEquals("Connected",
                    resolver.resolve(DisplayMessageResolver.KEY_GATEWAY_CONNECTED, "fallback"));
        } finally {
            Locale.setDefault(originalLocale);
        }
    }

    @Test
    void resolverShouldFallbackSafelyOnNullBlankAndMissingKeys() {
        DisplayMessageResolver partialResolver = new DisplayMessageResolver(Map.of(
                DisplayMessageResolver.KEY_GATEWAY_CONNECTED, "Connected",
                "blank.key", "   "
        ));

        assertFalse(partialResolver.hasKey(null));
        assertFalse(partialResolver.hasKey(" "));
        assertFalse(partialResolver.hasKey("blank.key"));
        assertFalse(partialResolver.hasKey("unknown.key"));
        assertTrue(partialResolver.hasKey(DisplayMessageResolver.KEY_GATEWAY_CONNECTED));

        assertEquals("fallback", partialResolver.resolve(null, "fallback"));
        assertEquals("fallback", partialResolver.resolve(" ", "fallback"));
        assertEquals("fallback", partialResolver.resolve("blank.key", "fallback"));
        assertEquals("fallback", partialResolver.resolve("unknown.key", "fallback"));
        assertEquals("Connected",
                partialResolver.resolve(DisplayMessageResolver.KEY_GATEWAY_CONNECTED, "fallback"));
    }
}
