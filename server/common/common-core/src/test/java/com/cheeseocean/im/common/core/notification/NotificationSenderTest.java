package com.cheeseocean.im.common.core.notification;

import com.cheeseocean.im.common.api.dto.message.SendMessageReq;
import com.cheeseocean.im.common.api.dto.message.SendMessageResp;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.MessageSource;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.api.message.MessageSender;
import com.cheeseocean.im.common.core.util.ObjectMapperFactory;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentCaptor.forClass;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class NotificationSenderTest {

    @Test
    void sendToUserShouldWrapPayloadIntoNotificationMessage() {
        MessageSender messageSender = mock(MessageSender.class);
        when(messageSender.sendMessage(any())).thenReturn(new SendMessageResp());

        NotificationSender sender = new NotificationSender(ObjectMapperFactory.createDefaultMapper());
        ReflectionTestUtils.setField(sender, "messageSender", messageSender);

        sender.sendToUser("system", "u100", ContentType.SYSTEM_NOTIFY, Map.of("event", "friend_request"));

        var reqCaptor = forClass(SendMessageReq.class);
        verify(messageSender).sendMessage(reqCaptor.capture());

        SendMessageReq req = reqCaptor.getValue();
        assertEquals("system", req.getMsg().getSenderId());
        assertEquals("u100", req.getMsg().getReceiverId());
        assertEquals(ChatType.NOTIFICATION, req.getMsg().getChatType());
        assertEquals(ContentType.SYSTEM_NOTIFY, req.getMsg().getContentType());
        assertEquals(MessageSource.SYSTEM, req.getMsg().getSource());
        assertEquals(PlatformType.UNKNOWN, req.getMsg().getPlatformType());
        assertEquals(false, req.getMsg().getOptions().getNeedUnreadCount());
        assertEquals(true, req.getMsg().getOptions().getNeedOfflinePush());
        assertEquals("System notifications", req.getMsg().getOfflinePushInfo().getTitle());
        assertNotNull(req.getMsg().getClientMsgId());
        assertEquals("{\"event\":\"friend_request\"}", new String(req.getMsg().getContent(), StandardCharsets.UTF_8));
    }

    @Test
    void sendToUsersShouldDeduplicateReceivers() {
        MessageSender messageSender = mock(MessageSender.class);
        when(messageSender.sendMessage(any())).thenReturn(new SendMessageResp());

        NotificationSender sender = new NotificationSender(ObjectMapperFactory.createDefaultMapper());
        ReflectionTestUtils.setField(sender, "messageSender", messageSender);

        sender.sendToUsers("system", List.of("u100", "u200", "u100"), ContentType.SYSTEM_NOTIFY, Map.of("ok", true));

        verify(messageSender, times(2)).sendMessage(any());
    }

    @Test
    void sendShouldRequireGroupIdForGroupSession() {
        MessageSender messageSender = mock(MessageSender.class);
        NotificationSender sender = new NotificationSender(ObjectMapperFactory.createDefaultMapper());
        ReflectionTestUtils.setField(sender, "messageSender", messageSender);

        assertThrows(
                IllegalArgumentException.class,
                () -> sender.send("system", null, null, ContentType.SYSTEM_NOTIFY, ChatType.GROUP, Map.of())
        );
    }

    @Test
    void sendToUserShouldPropagateAttributesToBuiltMessage() {
        MessageSender messageSender = mock(MessageSender.class);
        when(messageSender.sendMessage(any())).thenReturn(new SendMessageResp());

        NotificationSender sender = new NotificationSender(ObjectMapperFactory.createDefaultMapper());
        ReflectionTestUtils.setField(sender, "messageSender", messageSender);

        sender.sendToUser(
                "userA",
                "userB",
                ContentType.FRIEND_REQUEST,
                Map.of("peerUserId", "userA"),
                Map.of("notificationType", "friend_request_created", "actorUserId", "userA")
        );

        var reqCaptor = forClass(SendMessageReq.class);
        verify(messageSender).sendMessage(reqCaptor.capture());

        Map<String, String> attrs = reqCaptor.getValue().getMsg().getAttributes();
        assertNotNull(attrs);
        assertEquals("friend_request_created", attrs.get("notificationType"));
        assertEquals("userA", attrs.get("actorUserId"));
    }

    @Test
    void sendToUserShouldRouteGroupDismissedAsNotificationWithoutConversation() {
        MessageSender messageSender = mock(MessageSender.class);
        when(messageSender.sendMessage(any())).thenReturn(new SendMessageResp());

        NotificationSender sender = new NotificationSender(ObjectMapperFactory.createDefaultMapper());
        ReflectionTestUtils.setField(sender, "messageSender", messageSender);

        sender.sendToUser(
                "system",
                "u200",
                ContentType.GROUP_DISMISSED,
                Map.of("groupId", "g_100", "groupName", "研发群"),
                Map.of("notificationType", "group_dismissed", "groupId", "g_100", "groupName", "研发群")
        );

        var reqCaptor = forClass(SendMessageReq.class);
        verify(messageSender).sendMessage(reqCaptor.capture());

        SendMessageReq req = reqCaptor.getValue();
        assertEquals(ChatType.NOTIFICATION, req.getMsg().getChatType());
        assertEquals(ContentType.GROUP_DISMISSED, req.getMsg().getContentType());
        assertEquals(true, req.getMsg().getOptions().getNotification());
        assertEquals(false, req.getMsg().getOptions().getNeedUnreadCount());
        assertEquals(true, req.getMsg().getOptions().getNeedOnlinePush());
        assertEquals("g_100", req.getMsg().getAttributes().get("groupId"));
    }

    @Test
    void sendShouldRejectBlankSenderIdBeforeCallingMessageSender() {
        MessageSender messageSender = mock(MessageSender.class);
        NotificationSender sender = new NotificationSender(ObjectMapperFactory.createDefaultMapper());
        ReflectionTestUtils.setField(sender, "messageSender", messageSender);

        assertThrows(
                IllegalArgumentException.class,
                () -> sender.sendToUser(" ", "u100", ContentType.SYSTEM_NOTIFY, Map.of("ok", true))
        );
        assertThrows(
                IllegalArgumentException.class,
                () -> sender.send(null, null, "g1", ContentType.SYSTEM_NOTIFY, ChatType.GROUP, Map.of("ok", true))
        );
        assertThrows(
                IllegalArgumentException.class,
                () -> sender.send("system", " ", null, ContentType.SYSTEM_NOTIFY, ChatType.NOTIFICATION, Map.of("ok", true))
        );
        verify(messageSender, never()).sendMessage(any());
    }

    @Test
    void sendWithExplicitClientMsgIdShouldPreserveDeterministicId() {
        MessageSender messageSender = mock(MessageSender.class);
        when(messageSender.sendMessage(any())).thenReturn(new SendMessageResp());

        NotificationSender sender = new NotificationSender(ObjectMapperFactory.createDefaultMapper());
        ReflectionTestUtils.setField(sender, "messageSender", messageSender);

        sender.send(
                "system",
                "u100",
                null,
                ContentType.SYSTEM_NOTIFY,
                ChatType.NOTIFICATION,
                Map.of("event", "audit"),
                Map.of("k", "v"),
                "notify-fixed-1"
        );

        var reqCaptor = forClass(SendMessageReq.class);
        verify(messageSender).sendMessage(reqCaptor.capture());
        assertEquals("notify-fixed-1", reqCaptor.getValue().getMsg().getClientMsgId());
    }
}
