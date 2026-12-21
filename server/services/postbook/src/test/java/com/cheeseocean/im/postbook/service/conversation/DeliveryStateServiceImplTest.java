package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dto.conversation.DeliverySeqUpdate;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ControlEventTypeEnum;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.store.delivery.DeliveryStateStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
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
        UserConversation conversation = new UserConversation();
        conversation.setConversationId("s:u1:u2"); conversation.setChatType(ChatType.PRIVATE.getCode());
        conversation.setTargetId("u1");
        when(conversations.getConversation("u2", "s:u1:u2")).thenReturn(conversation);
        when(conversationState.getUserMaxSeq("u2", "s:u1:u2")).thenReturn(12L);
        when(deliveryState.advance("u2", "ios-1", "s:u1:u2", 12L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(12L, true));
        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                conversations, deliveryState, writer, null,
                ConversationVisibilityResolver.basic(conversationState, mock(UserConversationSyncPointRepository.class)),
                DeliveryNotificationBatchDispatcher.DEFAULT_CONTROL_EVENT_TTL_DAYS, null);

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
        UserConversation conversation = new UserConversation();
        conversation.setConversationId("s:u1:u2"); conversation.setChatType(ChatType.PRIVATE.getCode());
        when(conversations.getConversation("u2", "s:u1:u2")).thenReturn(conversation);
        when(syncPoints.getMaxSeq("u2", "s:u1:u2")).thenReturn(7L);
        when(deliveryState.advance("u2", "ios-1", "s:u1:u2", 7L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(7L, true));
        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                conversations, deliveryState, mock(DeliverySeqPersistenceWriter.class), null,
                ConversationVisibilityResolver.basic(conversationState, syncPoints),
                DeliveryNotificationBatchDispatcher.DEFAULT_CONTROL_EVENT_TTL_DAYS, null);

        DeliverySeqUpdate result = service.acknowledge("u2", "ios-1", "s:u1:u2", 99L, "op-2");

        assertEquals(7L, result.getDeliveredSeq());
        verify(deliveryState).advance("u2", "ios-1", "s:u1:u2", 7L);
    }

    @Test
    void unchangedRetryShouldRepairPersistenceAndSenderControlOutbox() {
        ConversationService conversations = mock(ConversationService.class);
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        DeliverySeqPersistenceWriter writer = mock(DeliverySeqPersistenceWriter.class);
        ConversationControlEventRepository controlEvents = mock(ConversationControlEventRepository.class);
        UserConversation conversation = new UserConversation();
        conversation.setConversationId("s:u1:u2");
        conversation.setChatType(ChatType.PRIVATE.getCode());
        conversation.setTargetId("u1");
        when(conversations.getConversation("u2", "s:u1:u2")).thenReturn(conversation);
        when(conversationState.getUserMaxSeq("u2", "s:u1:u2")).thenReturn(12L);
        when(deliveryState.advance("u2", "ios-1", "s:u1:u2", 12L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(12L, false));
        ConversationControlEvent saved = new ConversationControlEvent();
        saved.setEventId("delivery-event-1");
        when(controlEvents.appendBatch(ArgumentMatchers.anyList()))
                .thenReturn(List.of(saved));
        DeliveryNotificationBatchDispatcher dispatcher = new DeliveryNotificationBatchDispatcher(
                controlEvents, null, new ObjectMapper(), 1, 16, false);
        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                conversations, deliveryState, writer, dispatcher,
                ConversationVisibilityResolver.basic(conversationState, mock(UserConversationSyncPointRepository.class)),
                DeliveryNotificationBatchDispatcher.DEFAULT_CONTROL_EVENT_TTL_DAYS, null);

        long before = System.currentTimeMillis();
        DeliverySeqUpdate result = service.acknowledge("u2", "ios-1", "s:u1:u2", 12L, "op-retry");
        dispatcher.shutdown();
        long after = System.currentTimeMillis();

        assertEquals(false, result.isChanged());
        verify(writer).enqueue("u2", "ios-1", "s:u1:u2", 12L);
        long sevenDaysMs = 7L * 24 * 60 * 60 * 1000;
        verify(controlEvents).appendBatch(argThat(events ->
                events.size() == 1
                        && "delivery:u2:ios-1:s:u1:u2:12".equals(events.get(0).getEventId())
                        && events.get(0).getType() == ControlEventTypeEnum.DELIVERY_ADVANCED
                        && events.get(0).getTargetUserIds().equals(List.of("u1"))
                        && events.get(0).getPayload().contains("\"deliveredSeq\":12")
                        && events.get(0).getExpiresAt() >= before + sevenDaysMs
                        && events.get(0).getExpiresAt() <= after + sevenDaysMs + 1_000L));
    }

    @Test
    void acknowledgeShouldOffloadSenderNotificationToConfiguredExecutor() {
        ConversationService conversations = mock(ConversationService.class);
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        DeliverySeqPersistenceWriter writer = mock(DeliverySeqPersistenceWriter.class);
        ConversationControlEventRepository controlEvents = mock(ConversationControlEventRepository.class);
        UserConversation conversation = new UserConversation();
        conversation.setConversationId("s:u1:u2");
        conversation.setChatType(ChatType.PRIVATE.getCode());
        conversation.setTargetId("u1");
        when(conversations.getConversation("u2", "s:u1:u2")).thenReturn(conversation);
        when(conversationState.getUserMaxSeq("u2", "s:u1:u2")).thenReturn(15L);
        when(deliveryState.advance("u2", "ios-1", "s:u1:u2", 15L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(15L, true));

        DeliveryNotificationBatchDispatcher dispatcher = new DeliveryNotificationBatchDispatcher(
                controlEvents, null, new ObjectMapper(), 1, 16, false);
        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                conversations, deliveryState, writer, dispatcher,
                ConversationVisibilityResolver.basic(conversationState, mock(UserConversationSyncPointRepository.class)),
                7L, null);

        DeliverySeqUpdate result = service.acknowledge("u2", "ios-1", "s:u1:u2", 15L, "op-async");

        assertEquals(15L, result.getDeliveredSeq());
        Mockito.verifyNoInteractions(controlEvents);
        dispatcher.shutdown();
        verify(controlEvents).appendBatch(ArgumentMatchers.anyList());
    }
}
