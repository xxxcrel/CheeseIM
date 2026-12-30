package com.cheeseocean.im.postman.listener;

import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.event.OfflinePushEvent;
import com.cheeseocean.im.common.api.protocol.ProtoOfflinePushEventMapper;
import com.cheeseocean.im.common.api.route.OnlineRouteQueryService;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import com.cheeseocean.im.postman.entity.PushResult;
import com.cheeseocean.im.postman.service.impl.MessagePushServiceImpl;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class OfflinePostManEventListenerTest {

    @Test
    void offlinePushListenerShouldPropagateMalformedPayloadToQueueErrorHandler() {
        OnlineRouteQueryService onlineRouteQueryService = mock(OnlineRouteQueryService.class);
        MessagePushServiceImpl messagePushService = mock(MessagePushServiceImpl.class);
        OfflinePushEventListener listener = listener(messagePushService, onlineRouteQueryService);

        com.cheeseocean.im.common.core.queue.BatchMessageProcessingException ex = assertThrows(
                com.cheeseocean.im.common.core.queue.BatchMessageProcessingException.class,
                () -> listener.onMessage(new byte[]{(byte) 0x80}));
        org.junit.jupiter.api.Assertions.assertTrue(ex.isNonRetryable());

        verify(onlineRouteQueryService, never()).findByUser(any());
        verify(messagePushService, never()).pushOffline(any(OfflinePushEvent.class));
    }

    @Test
    void offlinePushListenerShouldPropagateRetryableRouteFailure() throws Exception {
        OnlineRouteQueryService onlineRouteQueryService = mock(OnlineRouteQueryService.class);
        when(onlineRouteQueryService.findByUser("userB"))
                .thenThrow(new IllegalStateException("route unavailable"));
        MessagePushServiceImpl messagePushService = mock(MessagePushServiceImpl.class);
        OfflinePushEventListener listener = listener(messagePushService, onlineRouteQueryService);
        byte[] payload = ProtoOfflinePushEventMapper.toProto(event()).toByteArray();

        assertThrows(IllegalStateException.class, () -> listener.onMessage(payload));
        verify(messagePushService, never()).pushOffline(any(OfflinePushEvent.class));
    }

    @Test
    void offlinePushListenerShouldSkipVendorPushWhenUserCameBackOnline() throws Exception {
        OnlineRouteQueryService onlineRouteQueryService = mock(OnlineRouteQueryService.class);
        when(onlineRouteQueryService.findByUser("userB")).thenReturn(List.of(new RouteSnapshot()));

        MessagePushServiceImpl messagePushService = mock(MessagePushServiceImpl.class);
        OfflinePushEventListener listener = listener(messagePushService, onlineRouteQueryService);

        listener.onMessage(ProtoOfflinePushEventMapper.toProto(event()).toByteArray());

        verify(messagePushService, never()).pushOffline(any(OfflinePushEvent.class));
    }

    @Test
    void offlinePushListenerShouldTriggerVendorPushWhenUserIsStillOffline() throws Exception {
        OnlineRouteQueryService onlineRouteQueryService = mock(OnlineRouteQueryService.class);
        when(onlineRouteQueryService.findByUser("userB")).thenReturn(List.of());

        MessagePushServiceImpl messagePushService = mock(MessagePushServiceImpl.class);
        when(messagePushService.pushOffline(any(OfflinePushEvent.class))).thenReturn(PushResult.success("userB", "offline-push"));

        OfflinePushEventListener listener = listener(messagePushService, onlineRouteQueryService);
        listener.onMessage(ProtoOfflinePushEventMapper.toProto(event()).toByteArray());

        verify(messagePushService).pushOffline(any(OfflinePushEvent.class));
    }

    @Test
    void deliveryQueueSaturatedShouldStillRecheckOnlineRouteAndSuppressVendorPushWhenOnline() throws Exception {
        OnlineRouteQueryService onlineRouteQueryService = mock(OnlineRouteQueryService.class);
        when(onlineRouteQueryService.findByUser("userB")).thenReturn(List.of(new RouteSnapshot()));
        MessagePushServiceImpl messagePushService = mock(MessagePushServiceImpl.class);

        OfflinePushEventListener listener = listener(messagePushService, onlineRouteQueryService);
        OfflinePushEvent saturated = event();
        saturated.setTriggerReason(com.cheeseocean.im.common.api.enums.OfflinePushTriggerReason.DELIVERY_QUEUE_SATURATED);
        listener.onMessage(ProtoOfflinePushEventMapper.toProto(saturated).toByteArray());

        verify(onlineRouteQueryService).findByUser("userB");
        verify(messagePushService, never()).pushOffline(any(OfflinePushEvent.class));
    }

    @Test
    void onBatchShouldLookUpFreshRoutesAndDispatchOfflineUsersConcurrently() throws Exception {
        OnlineRouteService onlineRouteService = mock(OnlineRouteService.class);
        when(onlineRouteService.findByUsers(anyCollection())).thenReturn(Map.of(
                "u-online", List.of(new RouteSnapshot()),
                "u-off-1", List.of(),
                "u-off-2", List.of()));
        MessagePushServiceImpl messagePushService = mock(MessagePushServiceImpl.class);
        when(messagePushService.pushOffline(any(OfflinePushEvent.class)))
                .thenAnswer(inv -> PushResult.success(inv.<OfflinePushEvent>getArgument(0).getUserId(), "ok"));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            @SuppressWarnings("unchecked")
            ObjectProvider<OnlineRouteService> routeProvider = mock(ObjectProvider.class);
            when(routeProvider.getIfAvailable()).thenReturn(onlineRouteService);
            @SuppressWarnings("unchecked")
            ObjectProvider<Executor> executorProvider = mock(ObjectProvider.class);
            when(executorProvider.getIfAvailable()).thenReturn(pool);

            OfflinePushEventListener listener = new OfflinePushEventListener(
                    messagePushService, routeProvider, executorProvider);

            OfflinePushEvent e1 = event();
            e1.setUserId("u-online");
            e1.setServerMsgId("m1");
            OfflinePushEvent e2 = event();
            e2.setUserId("u-off-1");
            e2.setServerMsgId("m2");
            OfflinePushEvent e3 = event();
            e3.setUserId("u-off-2");
            e3.setServerMsgId("m3");

            listener.onBatch(List.of(
                    ProtoOfflinePushEventMapper.toProto(e1).toByteArray(),
                    ProtoOfflinePushEventMapper.toProto(e2).toByteArray(),
                    ProtoOfflinePushEventMapper.toProto(e3).toByteArray()));

            verify(onlineRouteService).findByUsers(anyCollection());
            verify(messagePushService, times(2)).pushOffline(any(OfflinePushEvent.class));
        } finally {
            pool.shutdownNow();
        }
    }

    private static OfflinePushEvent event() {
        OfflinePushEvent event = new OfflinePushEvent();
        event.setUserId("userB");
        event.setConversationId("s:userA:userB");
        event.setSeq(11L);
        event.setServerMsgId("msg-1");
        event.setContent("hello");
        return event;
    }

    private static OfflinePushEventListener listener(
            MessagePushServiceImpl messagePushService,
            OnlineRouteQueryService onlineRouteQueryService) {
        OfflinePushEventListener listener = new OfflinePushEventListener(messagePushService, null, null);
        ReflectionTestUtils.setField(listener, "onlineRouteQueryService", onlineRouteQueryService);
        return listener;
    }
}
