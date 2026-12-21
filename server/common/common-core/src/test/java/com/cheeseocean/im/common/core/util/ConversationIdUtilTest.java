package com.cheeseocean.im.common.core.util;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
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

    @Test
    void buildCanonicalConversationIdHandlesAllFourTypesAndIgnoresSpoofedId() {
        Message single = new Message();
        single.setChatType(ChatType.PRIVATE);
        single.setSenderId("u2");
        single.setReceiverId("u1");
        single.setConversationId("s:attacker:victim");
        assertEquals("s:u1:u2", ConversationIdUtil.buildCanonicalConversationId(single));

        Message group = new Message();
        group.setChatType(ChatType.GROUP);
        group.setSenderId("u1");
        group.setGroupId("g10");
        group.setConversationId("g:other");
        assertEquals("g:g10", ConversationIdUtil.buildCanonicalConversationId(group));

        Message personalNotify = new Message();
        personalNotify.setChatType(ChatType.NOTIFICATION);
        personalNotify.setSenderId("sys");
        personalNotify.setReceiverId("u9");
        assertEquals("n:u9", ConversationIdUtil.buildCanonicalConversationId(personalNotify));

        Message flaggedPrivateNotify = new Message();
        flaggedPrivateNotify.setChatType(ChatType.PRIVATE);
        flaggedPrivateNotify.setSenderId("u3");
        flaggedPrivateNotify.setReceiverId("u9");
        MessageOptions notifyOpts = new MessageOptions();
        notifyOpts.setNotification(true);
        flaggedPrivateNotify.setOptions(notifyOpts);
        assertEquals("n:u9", ConversationIdUtil.buildCanonicalConversationId(flaggedPrivateNotify));

        Message groupNotify = new Message();
        groupNotify.setChatType(ChatType.GROUP);
        groupNotify.setSenderId("u3");
        groupNotify.setGroupId("g10");
        groupNotify.setOptions(notifyOpts);
        assertEquals("ng:g10", ConversationIdUtil.buildCanonicalConversationId(groupNotify));
    }

    @Test
    void buildCanonicalConversationIdRejectsMissingRequiredIds() {
        Message missingReceiver = new Message();
        missingReceiver.setChatType(ChatType.PRIVATE);
        missingReceiver.setSenderId("u1");
        assertThrows(IllegalArgumentException.class,
                () -> ConversationIdUtil.buildCanonicalConversationId(missingReceiver));

        Message missingGroup = new Message();
        missingGroup.setChatType(ChatType.GROUP);
        missingGroup.setSenderId("u1");
        assertThrows(IllegalArgumentException.class,
                () -> ConversationIdUtil.buildCanonicalConversationId(missingGroup));

        Message blankNotifyReceiver = new Message();
        blankNotifyReceiver.setChatType(ChatType.NOTIFICATION);
        blankNotifyReceiver.setReceiverId("  ");
        assertThrows(IllegalArgumentException.class,
                () -> ConversationIdUtil.buildCanonicalConversationId(blankNotifyReceiver));
    }

    @Test
    void buildIngressPartitionKeyUsesCanonicalIdentityAndFallsBackOnlyForIncompleteTransient() {
        Message notify = new Message();
        notify.setChatType(ChatType.PRIVATE);
        notify.setSenderId("u5");
        notify.setReceiverId("u2");
        MessageOptions transientNotify = new MessageOptions();
        transientNotify.setNotification(true);
        transientNotify.setNeedHistory(false);
        notify.setOptions(transientNotify);
        assertEquals("n:u2", ConversationIdUtil.buildIngressPartitionKey(notify));

        Message incompleteTransient = new Message();
        incompleteTransient.setChatType(ChatType.PRIVATE);
        incompleteTransient.setSenderId("");
        incompleteTransient.setReceiverId("u2");
        MessageOptions transientOnly = new MessageOptions();
        transientOnly.setNeedHistory(false);
        incompleteTransient.setOptions(transientOnly);
        assertEquals(":u2", ConversationIdUtil.buildIngressPartitionKey(incompleteTransient));
    }
}
