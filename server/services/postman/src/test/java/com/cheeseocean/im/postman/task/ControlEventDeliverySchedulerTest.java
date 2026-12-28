package com.cheeseocean.im.postman.task;

import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchPayload;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.ControlEventDeliveryStateEnum;
import com.cheeseocean.im.common.api.enums.ControlEventTypeEnum;
import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.common.core.util.ObjectMapperFactory;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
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
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        ConversationControlEvent first = event("event-1", List.of("u1", "u2"), "claim-1");
        ConversationControlEvent second = event("event-2", List.of("u3"), "claim-2");
        RouteSnapshot onlineRoute = new RouteSnapshot();
        onlineRoute.setGatewayNode("node-1");
        onlineRoute.setConnectionId("conn-1");
        when(repository.findClaimable(100)).thenReturn(List.of(first, second));
        when(repository.claimBatch(List.of(first, second), 30_000L)).thenReturn(List.of(first, second));
        when(routeReader.findByUsers(anyCollection())).thenReturn(Map.of(
                "u1", List.of(onlineRoute),
                "u2", List.of(),
                "u3", List.of(onlineRoute)));
        when(dispatcher.dispatchBatch(anyList())).thenReturn(List.of(Boolean.TRUE, Boolean.TRUE));
        when(repository.markDeliveredBatch(List.of(first, second))).thenReturn(2L);

        ControlEventDeliveryScheduler scheduler = new ControlEventDeliveryScheduler(
                repository, dispatcher, ObjectMapperFactory.createDefaultMapper(),
                null, routeReader, 100, 30_000L, 3, 5_000L, 1);

        scheduler.deliverClaimableEvents();

        verify(dispatcher, times(1)).dispatchBatch(argThat(list -> list.size() == 2
                && "u1".equals(list.get(0).getUserId())
                && "u3".equals(list.get(1).getUserId())));
        verify(repository, times(1)).claimBatch(List.of(first, second), 30_000L);
        verify(repository, times(1)).markDeliveredBatch(List.of(first, second));
    }

    @Test
    void messageSendRejectedControlEventShouldConvertToChatRecvEnvelopeWithRejectedContentType() {
        ConversationControlEventRepository repository = mock(ConversationControlEventRepository.class);
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        long rejectedAt = 1735368000000L;
        String payloadJson = "{\"conversationId\":\"g:crew\",\"serverMsgId\":\"srv-99\","
                + "\"clientMsgId\":\"cli-99\",\"senderId\":\"u7\",\"code\":1103,"
                + "\"permission\":\"NOT_MEMBER\",\"reason\":\"发送者不是群成员\",\"rejectedAt\":" + rejectedAt + "}";
        ConversationControlEvent event = new ConversationControlEvent();
        event.setEventId("send-rejected:srv-99");
        event.setCursor(700L);
        event.setConversationId("g:crew");
        event.setType(ControlEventTypeEnum.MESSAGE_SEND_REJECTED);
        event.setTargetUserIds(List.of("u7"));
        event.setPayload(payloadJson);
        event.setCreatedAt(rejectedAt);
        event.setDeliveryState(ControlEventDeliveryStateEnum.CLAIMED);
        event.setDeliveryAttempt(1);
        event.setClaimToken("claim-reject-1");

        when(repository.findClaimable(100)).thenReturn(List.of(event));
        when(repository.claim("send-rejected:srv-99", 30_000L)).thenReturn(Optional.of(event));
        when(dispatcher.dispatch(any())).thenReturn(true);
        when(repository.markDelivered("send-rejected:srv-99", "claim-reject-1")).thenReturn(true);

        ControlEventDeliveryScheduler scheduler = new ControlEventDeliveryScheduler(
                repository, dispatcher, ObjectMapperFactory.createDefaultMapper(), 100, 30_000L, 3);

        scheduler.deliverClaimableEvents();

        ArgumentCaptor<ControlNotificationReq> captor = ArgumentCaptor.forClass(ControlNotificationReq.class);
        verify(dispatcher).dispatch(captor.capture());
        ControlNotificationReq req = captor.getValue();
        assertEquals("u7", req.getUserId());
        assertEquals("send-rejected:srv-99", req.getDeliveryId());
        assertEquals(CommandType.CHAT_RECV, req.getEnvelope().getCommand());
        assertEquals("send-rejected:srv-99", req.getEnvelope().getRequestId());

        DispatchPayload dispatchPayload = assertInstanceOf(DispatchPayload.class, req.getEnvelope().getBody());
        assertEquals("send-rejected:srv-99", dispatchPayload.getDeliveryId());
        Message msg = dispatchPayload.getMsg();
        assertEquals("send-rejected:srv-99", msg.getServerMsgId());
        assertEquals("cli-99", msg.getClientMsgId());
        assertEquals("u7", msg.getSenderId());
        assertEquals(ChatType.GROUP, msg.getChatType());
        assertEquals("crew", msg.getGroupId());
        assertEquals(ContentType.MESSAGE_SEND_REJECTED, msg.getContentType());
        assertEquals(payloadJson, new String(msg.getContent(), StandardCharsets.UTF_8));
        assertEquals(rejectedAt, msg.getSendTime());
        assertEquals(rejectedAt, msg.getCreateTime());
        assertFalse(msg.getOptions().getNeedHistory());
        assertFalse(msg.getOptions().getNeedUnreadCount());
        assertTrue(msg.getOptions().getNeedOnlinePush());
        assertFalse(msg.getOptions().getNeedOfflinePush());
        assertTrue(msg.getOptions().getNotification());
        verify(repository).markDelivered("send-rejected:srv-99", "claim-reject-1");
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
