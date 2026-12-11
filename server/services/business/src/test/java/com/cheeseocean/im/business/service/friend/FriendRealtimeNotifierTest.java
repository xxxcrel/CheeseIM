package com.cheeseocean.im.business.service.friend;

import com.cheeseocean.im.common.api.dto.message.SendMessageResp;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.core.notification.NotificationSender;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class FriendRealtimeNotifierTest {

    @Test
    @SuppressWarnings("unchecked")
    void friendRequestCreatedShouldSendNotificationWithNotificationTypeToBothParticipants() {
        NotificationSender notificationSender = mock(NotificationSender.class);
        when(notificationSender.sendToUser(any(), any(), any(), any(), any()))
                .thenReturn(new SendMessageResp());

        FriendRealtimeNotifier notifier = new FriendRealtimeNotifier(notificationSender);

        notifier.friendRequestCreated("userA", "userB", "hello there");

        ArgumentCaptor<Map<String, String>> attrCaptor = ArgumentCaptor.forClass(Map.class);
        verify(notificationSender, times(2)).sendToUser(
                eq("userA"),
                any(),
                eq(ContentType.FRIEND_REQUEST),
                any(),
                attrCaptor.capture()
        );
        for (Map<String, String> attrs : attrCaptor.getAllValues()) {
            assertEquals("friend_request_created", attrs.get("notificationType"));
            assertEquals("userA", attrs.get("actorUserId"));
        }
    }
}
