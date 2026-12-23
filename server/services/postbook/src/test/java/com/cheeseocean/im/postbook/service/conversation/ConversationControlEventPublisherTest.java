package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ControlEventDeliveryStateEnum;
import com.cheeseocean.im.common.api.enums.ControlEventTypeEnum;
import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class ConversationControlEventPublisherTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void shouldSkipAlreadyDeliveredOutboxPartitionAndMarkPendingDeliveredWhenAllAccepted() {
        ConversationControlEventRepository repository = mock(ConversationControlEventRepository.class);
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);

        ConversationControlEvent delivered = new ConversationControlEvent();
        delivered.setEventId("read:u1:s:u1:u2:5#0");
        delivered.setTargetUserIds(List.of("u1"));
        delivered.setDeliveryState(ControlEventDeliveryStateEnum.DELIVERED);

        ConversationControlEvent pending = new ConversationControlEvent();
        pending.setEventId("read:u1:s:u1:u2:5#1");
        pending.setTargetUserIds(List.of("u2"));
        pending.setDeliveryState(ControlEventDeliveryStateEnum.PENDING);

        when(repository.appendPartitioned(any())).thenReturn(List.of(delivered, pending));
        when(dispatcher.dispatch(any())).thenReturn(true);

        ConversationControlEventPublisher.publish(
                repository,
                objectMapper,
                dispatcher,
                "s:u1:u2",
                "read:u1:s:u1:u2:5",
                ControlEventTypeEnum.READ_ADVANCED,
                CommandType.CHAT_READ,
                List.of("u1", "u2"),
                Map.of("readSeq", 5L),
                System.currentTimeMillis() + 60_000L,
                true);

        verify(dispatcher).dispatch(any());
        verify(repository).markDeliveredDirectly("read:u1:s:u1:u2:5#1");
        verify(repository, never()).markDeliveredDirectly("read:u1:s:u1:u2:5#0");
    }

    @Test
    void shouldRespectOutboxFailurePropagationPolicy() {
        ConversationControlEventRepository repository = mock(ConversationControlEventRepository.class);
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        when(repository.appendPartitioned(any())).thenThrow(new IllegalStateException("mongo down"));

        assertThrows(IllegalStateException.class, () -> ConversationControlEventPublisher.publish(
                repository,
                objectMapper,
                dispatcher,
                "s:u1:u2",
                "read:u1:s:u1:u2:6",
                ControlEventTypeEnum.READ_ADVANCED,
                CommandType.CHAT_READ,
                List.of("u2"),
                Map.of("readSeq", 6L),
                System.currentTimeMillis() + 60_000L,
                true));
        verify(dispatcher, never()).dispatch(any());

        assertDoesNotThrow(() -> ConversationControlEventPublisher.publish(
                repository,
                objectMapper,
                dispatcher,
                "s:u1:u2",
                "delivery:u1:d1:s:u1:u2:6",
                ControlEventTypeEnum.DELIVERY_ADVANCED,
                CommandType.CHAT_DELIVERY,
                List.of("u2"),
                Map.of("deliveredSeq", 6L),
                System.currentTimeMillis() + 60_000L,
                false));
        verify(dispatcher).dispatch(any());
    }
}
