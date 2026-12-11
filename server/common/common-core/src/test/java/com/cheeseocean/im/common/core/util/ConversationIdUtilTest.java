package com.cheeseocean.im.common.core.util;

import com.cheeseocean.im.common.api.enums.ChatType;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * @author xxxcrel
 */
class ConversationIdUtilTest {

    @Test
    void singleConversationIdIsOrderIndependent() {
        assertEquals("s:u100:u200", ConversationIdUtil.single("u200", "u100"));
    }

    @Test
    void buildConversationIdSupportsGroupAndNotification() {
        assertEquals("g:g1", ConversationIdUtil.buildConversationId(ChatType.GROUP, null, null, "g1"));
        assertEquals("n:u9", ConversationIdUtil.buildConversationId(ChatType.NOTIFICATION, null, "u9", null));
    }

    @Test
    void unsupportedSessionTypeThrows() {
        assertThrows(IllegalArgumentException.class,
                () -> ConversationIdUtil.buildConversationId(null, "u1", "u2", null));
    }
}
