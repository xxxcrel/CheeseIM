package com.cheeseocean.im.postmaster.service;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SendMessageReq;
import com.cheeseocean.im.common.api.dto.message.SendMessageResp;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionRequest;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionResult;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionService;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.store.idempotency.message.MessageSendInboxStore;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class MessageSenderImplTest {

    @Test
    void sendMessageShouldUseAggregatedPermissionAndDisableOfflinePushWhenDisturbed() {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        MessageSendPermissionService permissionService = mock(MessageSendPermissionService.class);
        MessageSendInboxStore inboxStore = acquiredInboxStore();
        MessageSenderImpl sender = new MessageSenderImpl(
                queueAdapter, inboxStore, mock(MessageHistoryRepository.class), null, null);
        ReflectionTestUtils.setField(sender, "messageSendPermissionService", permissionService);
        when(permissionService.check(any(MessageSendPermissionRequest.class))).thenReturn(
                MessageSendPermissionResult.allow(
                        ReceiveOption.DO_NOT_DISTURB.getCode(),
                        ReceiveOption.RECEIVE.getCode()));
        Message message = privateTextMessage();

        SendMessageResp response = sender.sendMessage(new SendMessageReq(message));

        assertTrue(response.isAccepted());
        assertNotNull(message.getServerMsgId());
        assertFalse(message.getOptions().getNeedOfflinePush());
        verify(permissionService).check(any(MessageSendPermissionRequest.class));
        verify(queueAdapter).send(eq(TopicNames.INGRESS), anyString(), any(byte[].class));
    }

    @Test
    void sendMessageShouldRejectWhenAggregatedPermissionIsBlocked() {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        MessageSendPermissionService permissionService = mock(MessageSendPermissionService.class);
        MessageSenderImpl sender = new MessageSenderImpl(
                queueAdapter, acquiredInboxStore(), mock(MessageHistoryRepository.class), null, null);
        ReflectionTestUtils.setField(sender, "messageSendPermissionService", permissionService);
        when(permissionService.check(any(MessageSendPermissionRequest.class))).thenReturn(
                MessageSendPermissionResult.blocked(
                        ReceiveOption.RECEIVE.getCode(),
                        ReceiveOption.RECEIVE.getCode()));
        Message message = privateTextMessage();

        SendMessageResp response = sender.sendMessage(new SendMessageReq(message));

        assertFalse(response.isAccepted());
        verify(permissionService).check(any(MessageSendPermissionRequest.class));
        verify(queueAdapter, never()).send(anyString(), anyString(), any(byte[].class));
    }

    @Test
    void sendMessageShouldRecoverPersistedServerMsgIdWhenSendInboxExpired() {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        MessageSendInboxStore inboxStore = acquiredInboxStore();
        MessageHistoryRepository historyRepository = mock(MessageHistoryRepository.class);
        MessageIdMapping mapping = new MessageIdMapping();
        mapping.setConversationId("s:u1:u2");
        mapping.setSenderId("u1");
        mapping.setClientMsgId("client-1");
        mapping.setServerMsgId("srv-durable-1");
        mapping.setSeq(7L);
        mapping.setSendTime(9_999L);
        when(historyRepository.findMappingByClientMessageId("s:u1:u2", "u1", "client-1")).thenReturn(mapping);
        when(historyRepository.findSlot("s:u1:u2", 7L))
                .thenReturn(slot(7L, "srv-durable-1", "u1", "u2", "hello"));

        MessageSenderImpl sender = new MessageSenderImpl(queueAdapter, inboxStore, historyRepository, null, null);
        Message message = privateTextMessage();
        message.setContent("hello".getBytes());

        SendMessageResp response = sender.sendMessage(new SendMessageReq(message));

        assertTrue(response.isAccepted());
        assertEquals("srv-durable-1", response.getServerMsgId());
        assertEquals(9_999L, response.getAcceptedAt());
        verify(queueAdapter, never()).send(anyString(), anyString(), any(byte[].class));
        verify(inboxStore).markAccepted(anyString(), anyString(), eq("srv-durable-1"), eq(9_999L));
    }

    @Test
    void sendMessageShouldRejectConflictWhenSendInboxExpiredAndPayloadDiffers() {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        MessageSendInboxStore inboxStore = acquiredInboxStore();
        MessageHistoryRepository historyRepository = mock(MessageHistoryRepository.class);
        MessageIdMapping mapping = new MessageIdMapping();
        mapping.setConversationId("s:u1:u2");
        mapping.setSenderId("u1");
        mapping.setClientMsgId("client-1");
        mapping.setServerMsgId("srv-durable-1");
        mapping.setSeq(7L);
        mapping.setSendTime(9_999L);
        when(historyRepository.findMappingByClientMessageId("s:u1:u2", "u1", "client-1")).thenReturn(mapping);
        when(historyRepository.findSlot("s:u1:u2", 7L))
                .thenReturn(slot(7L, "srv-durable-1", "u1", "u2", "original"));

        MessageSenderImpl sender = new MessageSenderImpl(queueAdapter, inboxStore, historyRepository, null, null);
        Message conflicting = privateTextMessage();
        conflicting.setContent("tampered".getBytes());

        SendMessageResp response = sender.sendMessage(new SendMessageReq(conflicting));

        assertFalse(response.isAccepted());
        assertEquals(ErrorCode.IDEMPOTENCY_CONFLICT.getCode(), response.getErrorCode());
        verify(queueAdapter, never()).send(anyString(), anyString(), any(byte[].class));
        verify(inboxStore).release(anyString(), anyString());
    }

    @Test
    void constructorShouldFailFastWhenHistoryRepositoryIsMissing() {
        assertThrows(NullPointerException.class, () -> new MessageSenderImpl(
                mock(QueueAdapter.class), acquiredInboxStore(), null, null, null));
    }

    private MessageSlot slot(
            long seq, String serverMsgId, String senderId, String receiverId, String text) {
        MessageSlot slot = new MessageSlot();
        slot.setSeq(seq);
        slot.setServerMsgId(serverMsgId);
        slot.setSenderId(senderId);
        slot.setReceiverId(receiverId);
        slot.setSessionType(ChatType.PRIVATE.getCode());
        slot.setContentType(ContentType.TEXT.getCode());
        slot.setContent(text.getBytes());
        return slot;
    }

    private Message privateTextMessage() {
        Message message = new Message();
        message.setClientMsgId("client-1");
        message.setSenderId("u1");
        message.setReceiverId("u2");
        message.setChatType(ChatType.PRIVATE);
        message.setContentType(ContentType.TEXT);
        return message;
    }

    private MessageSendInboxStore acquiredInboxStore() {
        MessageSendInboxStore store = mock(MessageSendInboxStore.class);
        when(store.claim(anyString(), anyString(), anyString(), anyString(), anyLong()))
                .thenAnswer(invocation -> new MessageSendInboxStore.Claim(
                        MessageSendInboxStore.ClaimStatus.ACQUIRED,
                        invocation.getArgument(2),
                        1_000L,
                        0L,
                        null));
        when(store.bindEffectiveOfflinePush(anyString(), anyString(), ArgumentMatchers.anyBoolean()))
                .thenAnswer(invocation -> invocation.getArgument(2));
        when(store.markAccepted(anyString(), anyString(), anyString(), anyLong()))
                .thenAnswer(invocation -> new MessageSendInboxStore.Acceptance(invocation.getArgument(3), true));
        return store;
    }
}
