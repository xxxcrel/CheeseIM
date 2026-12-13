package com.cheeseocean.im.postman.task;

import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.enums.ControlEventDeliveryStateEnum;
import com.cheeseocean.im.common.api.enums.ControlEventTypeEnum;
import com.cheeseocean.im.common.api.rpc.ControlNotificationDispatcher;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.common.core.util.ObjectMapperFactory;
import com.cheeseocean.im.postman.route.DirectRedisOnlineRouteReader;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class ControlEventDeliverySchedulerTest {

    @Test
    void shouldDeliverOnlyTargetsInClaimedPartitionAndConfirmItIndependently() {
        ConversationControlEventRepository repository = mock(ConversationControlEventRepository.class);
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        ConversationControlEvent event = event();
        when(repository.findClaimable(100)).thenReturn(List.of(event));
        when(repository.claim("event-shard-7", 30_000L)).thenReturn(Optional.of(event));
        when(dispatcher.dispatch(any())).thenReturn(true);
        when(repository.markDelivered("event-shard-7", "claim-1")).thenReturn(true);
        ControlEventDeliveryScheduler scheduler = new ControlEventDeliveryScheduler(
                repository, dispatcher, ObjectMapperFactory.createDefaultMapper(), 100, 30_000L, 3);

        scheduler.deliverClaimableEvents();

        verify(dispatcher).dispatch(argThat(request -> "u7".equals(request.getUserId())
                && "event-shard-7".equals(request.getDeliveryId())));
        verify(repository).markDelivered("event-shard-7", "claim-1");
    }

    @Test
    void duplicateCandidateShouldOnlyBeClaimedAndDeliveredOnce() {
        ConversationControlEventRepository repository = mock(ConversationControlEventRepository.class);
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        ConversationControlEvent event = event();
        when(repository.findClaimable(100)).thenReturn(List.of(event, event));
        when(repository.claim("event-shard-7", 30_000L)).thenReturn(Optional.of(event));
        when(dispatcher.dispatch(any())).thenReturn(true);
        when(repository.markDelivered("event-shard-7", "claim-1")).thenReturn(true);
        ControlEventDeliveryScheduler scheduler = new ControlEventDeliveryScheduler(
                repository, dispatcher, ObjectMapperFactory.createDefaultMapper(), 100, 30_000L, 3);

        scheduler.deliverClaimableEvents();

        verify(repository, times(1)).claim("event-shard-7", 30_000L);
        verify(dispatcher, times(1)).dispatch(any());
    }

    @Test
    void emptyPollsShouldBackoffAndImmediatelyResetWhenEventsArrive() {
        ConversationControlEventRepository repository = mock(ConversationControlEventRepository.class);
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        ConversationControlEvent event = event();
        when(repository.findClaimable(100))
                .thenReturn(List.of())
                .thenReturn(List.of())
                .thenReturn(List.of())
                .thenReturn(List.of(event))
                .thenReturn(List.of(event));
        when(repository.claim("event-shard-7", 30_000L)).thenReturn(Optional.of(event));
        when(dispatcher.dispatch(any())).thenReturn(true);
        when(repository.markDelivered("event-shard-7", "claim-1")).thenReturn(true);
        ControlEventDeliveryScheduler scheduler = new ControlEventDeliveryScheduler(
                repository, dispatcher, ObjectMapperFactory.createDefaultMapper(), 100, 30_000L, 3);

        // 连续空扫描应触发 1、2、4 周期跳过：10 次 tick 只触发 4 次 Mongo 查询
        // tick 1 -> poll#1 empty (skip=1)
        // tick 2 -> skipped
        // tick 3 -> poll#2 empty (skip=2)
        // tick 4,5 -> skipped
        // tick 6 -> poll#3 empty (skip=4)
        // tick 7,8,9,10 -> skipped
        for (int tick = 0; tick < 10; tick++) {
            scheduler.deliverClaimableEvents();
        }
        verify(repository, times(3)).findClaimable(100);

        // tick 11 -> poll#4 发现事件，立即清零退避；tick 12 不应被跳过
        scheduler.deliverClaimableEvents();
        scheduler.deliverClaimableEvents();
        verify(repository, times(5)).findClaimable(100);
        verify(dispatcher, times(2)).dispatch(any());
    }

    @Test
    void confirmedOfflineTargetsShouldFastSkipRetriesAndMarkDeliveredOnFirstAttempt() {
        ConversationControlEventRepository repository = mock(ConversationControlEventRepository.class);
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        DirectRedisOnlineRouteReader routeReader = mock(DirectRedisOnlineRouteReader.class);
        ConversationControlEvent event = event();
        when(repository.findClaimable(100)).thenReturn(List.of(event));
        when(repository.claim("event-shard-7", 30_000L)).thenReturn(Optional.of(event));
        when(routeReader.findByUsers(anyCollection())).thenReturn(Map.of("u7", List.of()));
        when(repository.markDelivered("event-shard-7", "claim-1")).thenReturn(true);

        ControlEventDeliveryScheduler scheduler = new ControlEventDeliveryScheduler(
                repository, dispatcher, ObjectMapperFactory.createDefaultMapper(),
                null, routeReader, 100, 30_000L, 3, 5_000L, 1);

        scheduler.deliverClaimableEvents();

        verify(dispatcher, never()).dispatch(any());
        verify(dispatcher, never()).dispatchBatch(anyList());
        verify(repository).markDelivered("event-shard-7", "claim-1");
    }

    @Test
    void bucketEventsWithMixedOnlineAndOfflineTargetsShouldBatchOnlineDispatchAndConvergeImmediately() {
        ConversationControlEventRepository repository = mock(ConversationControlEventRepository.class);
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        DirectRedisOnlineRouteReader routeReader = mock(DirectRedisOnlineRouteReader.class);
        ConversationControlEvent first = event("event-1", List.of("u1", "u2"), "claim-1");
        ConversationControlEvent second = event("event-2", List.of("u3"), "claim-2");
        RouteSnapshot onlineRoute = new RouteSnapshot();
        onlineRoute.setGatewayNode("node-1");
        onlineRoute.setConnectionId("conn-1");
        when(repository.findClaimable(100)).thenReturn(List.of(first, second));
        when(repository.claim("event-1", 30_000L)).thenReturn(Optional.of(first));
        when(repository.claim("event-2", 30_000L)).thenReturn(Optional.of(second));
        when(routeReader.findByUsers(anyCollection())).thenReturn(Map.of(
                "u1", List.of(onlineRoute),
                "u2", List.of(),
                "u3", List.of(onlineRoute)));
        when(dispatcher.dispatchBatch(anyList())).thenReturn(List.of(Boolean.TRUE, Boolean.TRUE));
        when(repository.markDelivered("event-1", "claim-1")).thenReturn(true);
        when(repository.markDelivered("event-2", "claim-2")).thenReturn(true);

        ControlEventDeliveryScheduler scheduler = new ControlEventDeliveryScheduler(
                repository, dispatcher, ObjectMapperFactory.createDefaultMapper(),
                null, routeReader, 100, 30_000L, 3, 5_000L, 1);

        scheduler.deliverClaimableEvents();

        verify(dispatcher, times(1)).dispatchBatch(argThat(list -> list.size() == 2
                && "u1".equals(list.get(0).getUserId())
                && "u3".equals(list.get(1).getUserId())));
        verify(repository).markDelivered("event-1", "claim-1");
        verify(repository).markDelivered("event-2", "claim-2");
    }

    private ConversationControlEvent event() {
        return event("event-shard-7", List.of("u7"), "claim-1");
    }

    private ConversationControlEvent event(String eventId, List<String> targets, String claimToken) {
        ConversationControlEvent event = new ConversationControlEvent();
        event.setEventId(eventId);
        event.setCursor(647L);
        event.setConversationId("g:crew");
        event.setType(ControlEventTypeEnum.MESSAGE_REVOKED);
        event.setTargetUserIds(targets);
        event.setPayload("{\"conversationId\":\"g:crew\"}");
        event.setDeliveryState(ControlEventDeliveryStateEnum.CLAIMED);
        event.setDeliveryAttempt(1);
        event.setClaimToken(claimToken);
        return event;
    }
}
