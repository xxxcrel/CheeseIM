package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import com.cheeseocean.im.common.api.dto.conversation.DeliverySeqUpdate;
import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.store.delivery.DeliveryStateStore;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class DeliveryStateServiceImplTest {

    @Test
    void shouldClampToVisibleMaxAndPersistOnlyActualDeviceHighWatermark() {
        ConversationService conversations = mock(ConversationService.class);
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        DeliverySeqPersistenceWriter writer = mock(DeliverySeqPersistenceWriter.class);
        UserConversation conversation = privateConversation("s:u1:u2", "u1");
        when(conversations.getConversation("u2", "s:u1:u2")).thenReturn(conversation);
        when(conversationState.getUserMaxSeq("u2", "s:u1:u2")).thenReturn(12L);
        when(deliveryState.advance("u2", "ios-1", "s:u1:u2", 12L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(12L, true));
        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                conversations, deliveryState, writer, null,
                ConversationVisibilityResolver.basic(conversationState, mock(UserConversationSyncPointRepository.class)));

        DeliverySeqUpdate result = service.acknowledge("u2", "ios-1", "s:u1:u2", 99L, "op-1");

        assertEquals(12L, result.getDeliveredSeq());
        verify(writer).enqueue("u2", "ios-1", "s:u1:u2", 12L);
    }

    @Test
    void shouldFallbackToPersistedUserMaxWhenRedisHotStateIsMissing() {
        ConversationService conversations = mock(ConversationService.class);
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        UserConversation conversation = privateConversation("s:u1:u2", "u1");
        when(conversations.getConversation("u2", "s:u1:u2")).thenReturn(conversation);
        when(syncPoints.getMaxSeq("u2", "s:u1:u2")).thenReturn(7L);
        when(deliveryState.advance("u2", "ios-1", "s:u1:u2", 7L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(7L, true));
        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                conversations, deliveryState, mock(DeliverySeqPersistenceWriter.class), null,
                ConversationVisibilityResolver.basic(conversationState, syncPoints));

        DeliverySeqUpdate result = service.acknowledge("u2", "ios-1", "s:u1:u2", 99L, "op-2");

        assertEquals(7L, result.getDeliveredSeq());
        verify(deliveryState).advance("u2", "ios-1", "s:u1:u2", 7L);
    }

    @Test
    void unchangedSameWatermarkRetryShouldRepairPersistenceAndDispatchOnlineWithoutControlOutbox() {
        ConversationService conversations = mock(ConversationService.class);
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        DeliverySeqPersistenceWriter writer = mock(DeliverySeqPersistenceWriter.class);
        ConversationControlEventRepository controlEvents = mock(ConversationControlEventRepository.class);
        ControlNotificationDispatcher onlineDispatcher = mock(ControlNotificationDispatcher.class);
        when(onlineDispatcher.dispatch(any(ControlNotificationReq.class))).thenReturn(true);

        UserConversation conversation = privateConversation("s:u1:u2", "u1");
        when(conversations.getConversation("u2", "s:u1:u2")).thenReturn(conversation);
        when(conversationState.getUserMaxSeq("u2", "s:u1:u2")).thenReturn(12L);
        when(deliveryState.advance("u2", "ios-1", "s:u1:u2", 12L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(12L, false));

        DeliveryNotificationBatchDispatcher batchDispatcher =
                new DeliveryNotificationBatchDispatcher(1, 16, false);
        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                conversations, deliveryState, writer, batchDispatcher,
                ConversationVisibilityResolver.basic(conversationState, mock(UserConversationSyncPointRepository.class)),
                null, onlineDispatcher);

        long before = System.currentTimeMillis();
        DeliverySeqUpdate result = service.acknowledge("u2", "ios-1", "s:u1:u2", 12L, "op-retry");
        verifyNoInteractions(onlineDispatcher);
        batchDispatcher.shutdown();
        long after = System.currentTimeMillis();

        assertFalse(result.isChanged());
        verify(writer).enqueue("u2", "ios-1", "s:u1:u2", 12L);
        verifyNoInteractions(controlEvents);

        ArgumentCaptor<ControlNotificationReq> captor = ArgumentCaptor.forClass(ControlNotificationReq.class);
        verify(onlineDispatcher, times(1)).dispatch(captor.capture());
        verify(onlineDispatcher, never()).dispatchBatch(anyList());
        ControlNotificationReq req = captor.getValue();
        assertEquals("u1", req.getUserId());
        assertEquals("delivery:u2:ios-1:s:u1:u2:12", req.getDeliveryId());
        assertEquals(CommandType.CHAT_DELIVERY, req.getEnvelope().getCommand());
        assertEquals("delivery:u2:ios-1:s:u1:u2:12", req.getEnvelope().getRequestId());
        Map<?, ?> body = assertInstanceOf(Map.class, req.getEnvelope().getBody());
        assertEquals("s:u1:u2", body.get("conversationId"));
        assertEquals("u2", body.get("recipientId"));
        assertEquals("ios-1", body.get("deviceId"));
        assertEquals(12L, body.get("deliveredSeq"));
        long updatedAt = (Long) body.get("updatedAt");
        assertTrue(updatedAt >= before && updatedAt <= after);
    }

    @Test
    void multipleAcksInMicroBatchShouldCoalescePerDeviceConversationToHighestDeliveredSeqAndBatchDispatch() {
        ConversationService conversations = mock(ConversationService.class);
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        DeliverySeqPersistenceWriter writer = mock(DeliverySeqPersistenceWriter.class);
        ConversationControlEventRepository controlEvents = mock(ConversationControlEventRepository.class);
        ControlNotificationDispatcher onlineDispatcher = mock(ControlNotificationDispatcher.class);
        when(onlineDispatcher.dispatchBatch(anyList())).thenReturn(List.of(Boolean.TRUE, Boolean.TRUE));

        when(conversations.getConversation("u2", "s:u1:u2"))
                .thenReturn(privateConversation("s:u1:u2", "u1"));
        when(conversations.getConversation("u3", "s:u1:u3"))
                .thenReturn(privateConversation("s:u1:u3", "u1"));
        when(conversationState.getUserMaxSeq("u2", "s:u1:u2")).thenReturn(20L);
        when(conversationState.getUserMaxSeq("u3", "s:u1:u3")).thenReturn(10L);

        when(deliveryState.advance("u2", "ios-1", "s:u1:u2", 10L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(10L, true));
        when(deliveryState.advance("u2", "ios-1", "s:u1:u2", 18L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(18L, true));
        when(deliveryState.advance("u2", "ios-1", "s:u1:u2", 15L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(18L, false));
        when(deliveryState.advance("u3", "android-1", "s:u1:u3", 8L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(8L, true));

        DeliveryNotificationBatchDispatcher batchDispatcher =
                new DeliveryNotificationBatchDispatcher(1, 32, false);
        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                conversations, deliveryState, writer, batchDispatcher,
                ConversationVisibilityResolver.basic(conversationState, mock(UserConversationSyncPointRepository.class)),
                null, onlineDispatcher);

        // 同设备同会话连续 ACK 10 -> 18，再收到乱序旧 ACK 15（短路）；另一会话设备 ACK 8。
        assertEquals(10L, service.acknowledge("u2", "ios-1", "s:u1:u2", 10L, "op-10").getDeliveredSeq());
        assertEquals(18L, service.acknowledge("u2", "ios-1", "s:u1:u2", 18L, "op-18").getDeliveredSeq());
        DeliverySeqUpdate stale = service.acknowledge("u2", "ios-1", "s:u1:u2", 15L, "op-15");
        assertFalse(stale.isChanged());
        assertEquals(18L, stale.getDeliveredSeq());
        assertEquals(8L, service.acknowledge("u3", "android-1", "s:u1:u3", 8L, "op-8").getDeliveredSeq());

        // 刷排前全部异步入队，零同步通知，零 Outbox 交互。
        verifyNoInteractions(onlineDispatcher, controlEvents);
        batchDispatcher.shutdown();

        verifyNoInteractions(controlEvents);
        verify(writer, times(1)).enqueue("u2", "ios-1", "s:u1:u2", 10L);
        verify(writer, times(1)).enqueue("u2", "ios-1", "s:u1:u2", 18L);
        verify(writer, never()).enqueue("u2", "ios-1", "s:u1:u2", 15L);
        verify(writer, times(1)).enqueue("u3", "android-1", "s:u1:u3", 8L);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ControlNotificationReq>> batchCaptor = ArgumentCaptor.forClass(List.class);
        verify(onlineDispatcher, times(1)).dispatchBatch(batchCaptor.capture());
        verify(onlineDispatcher, never()).dispatch(any());

        List<ControlNotificationReq> sent = batchCaptor.getValue();
        assertEquals(2, sent.size());
        assertEquals("delivery:u2:ios-1:s:u1:u2:18", sent.get(0).getDeliveryId());
        assertEquals(18L, ((Map<?, ?>) sent.get(0).getEnvelope().getBody()).get("deliveredSeq"));
        assertEquals("delivery:u3:android-1:s:u1:u3:8", sent.get(1).getDeliveryId());
        assertEquals(8L, ((Map<?, ?>) sent.get(1).getEnvelope().getBody()).get("deliveredSeq"));
    }

    @Test
    void offlineSenderOrDispatchExceptionShouldSwallowWithoutRetryingOrWritingOutbox() {
        ControlNotificationDispatcher failingDispatcher = mock(ControlNotificationDispatcher.class);
        when(failingDispatcher.dispatch(any())).thenThrow(new IllegalStateException("gateway unreachable"));

        DeliveryNotificationBatchDispatcher batchDispatcher =
                new DeliveryNotificationBatchDispatcher(1, 16, false);
        batchDispatcher.enqueue("s:u1:u2", "u2", "ios-1", "u1", 15L, System.currentTimeMillis(), failingDispatcher);

        assertDoesNotThrow(batchDispatcher::shutdown);
        verify(failingDispatcher, times(1)).dispatch(any());
    }

    private static UserConversation privateConversation(String conversationId, String targetId) {
        UserConversation conversation = new UserConversation();
        conversation.setConversationId(conversationId);
        conversation.setChatType(ChatType.PRIVATE.getCode());
        conversation.setTargetId(targetId);
        return conversation;
    }
}
