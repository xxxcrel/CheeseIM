package com.cheeseocean.im.postmaster.delivery;

import com.cheeseocean.im.common.api.dispatch.OnlineDispatcher;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageResp;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchResult;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.event.OfflinePushEvent;
import com.cheeseocean.im.common.api.protocol.ProtoOfflinePushEventMapper;
import com.cheeseocean.im.common.api.route.OnlineRouteQueryService;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.gateway.AsyncGatewayPushTransport;
import com.cheeseocean.im.common.core.gateway.GatewayPushFailureReason;
import com.cheeseocean.im.common.core.gateway.GatewayPushResult;
import com.cheeseocean.im.common.core.gateway.GatewayPushTransport;
import com.cheeseocean.im.common.core.push.OfflinePushEventFactory;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import com.cheeseocean.im.postmaster.sender.OfflinePushEventProducer;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class OnlineDeliveryDispatcherTest {

    @Test
    void dispatcherShouldPropagateRetryableRouteFailure() {
        OnlineRouteQueryService routeQueryRpc = mock(OnlineRouteQueryService.class);
        OnlineDispatcher onlineDispatcher = mock(OnlineDispatcher.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        when(routeQueryRpc.findByUser("userB")).thenThrow(new IllegalStateException("route unavailable"));

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                routeQueryRpc, null, onlineDispatcher, new OfflinePushEventProducer(queueAdapter),
                null, new OfflinePushEventFactory());

        assertThrows(IllegalStateException.class, () -> dispatcher.deliver(message(true)));
        verify(queueAdapter, never()).send(any(), any(), any(byte[].class));
    }

    @Test
    void dispatcherShouldDispatchOnlineWhenRoutesExist() {
        OnlineRouteQueryService routeQueryRpc = mock(OnlineRouteQueryService.class);
        OnlineDispatcher onlineDispatcher = mock(OnlineDispatcher.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);

        when(routeQueryRpc.findByUser("userB")).thenReturn(List.of(route("userB", "ios-1")));
        DispatchMessageResp dispatchResp = new DispatchMessageResp();
        dispatchResp.setResults(List.of(new DispatchResult("conn-1", true, "OK", "delivered")));
        when(onlineDispatcher.dispatchMessage(any())).thenReturn(dispatchResp);

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                routeQueryRpc, null, onlineDispatcher, new OfflinePushEventProducer(queueAdapter),
                null, new OfflinePushEventFactory());
        Message message = message(true);
        message.setGatewayRecvAtMs(1000L);
        dispatcher.handle(message);

        ArgumentCaptor<DispatchMessageReq> captor = ArgumentCaptor.forClass(DispatchMessageReq.class);
        verify(onlineDispatcher).dispatchMessage(captor.capture());
        assertEquals(1000L, captor.getValue().getPayload().getMsg().getGatewayRecvAtMs());
        verify(queueAdapter, never()).send(eq(TopicNames.OFFLINE_PUSH), eq("userB"), any(byte[].class));
    }

    @Test
    void dispatcherShouldQueueOfflinePushWhenUserIsOffline() {
        OnlineRouteQueryService routeQueryRpc = mock(OnlineRouteQueryService.class);
        OnlineDispatcher onlineDispatcher = mock(OnlineDispatcher.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);

        when(routeQueryRpc.findByUser("userB")).thenReturn(List.of());

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                routeQueryRpc, null, onlineDispatcher, new OfflinePushEventProducer(queueAdapter),
                null, new OfflinePushEventFactory());
        dispatcher.handle(message(true));

        verify(onlineDispatcher, never()).dispatchMessage(any());
        verify(queueAdapter).send(eq(TopicNames.OFFLINE_PUSH), eq("userB"), any(byte[].class));
    }

    @Test
    void dispatcherShouldSkipOfflinePushWhenOptionIsDisabled() {
        OnlineRouteQueryService routeQueryRpc = mock(OnlineRouteQueryService.class);
        OnlineDispatcher onlineDispatcher = mock(OnlineDispatcher.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);

        when(routeQueryRpc.findByUser("userB")).thenReturn(List.of());

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                routeQueryRpc, null, onlineDispatcher, new OfflinePushEventProducer(queueAdapter),
                null, new OfflinePushEventFactory());
        dispatcher.handle(message(false));

        verify(onlineDispatcher, never()).dispatchMessage(any());
        verify(queueAdapter, never()).send(eq(TopicNames.OFFLINE_PUSH), eq("userB"), any(byte[].class));
    }

    @Test
    void dispatcherShouldPropagateNotificationMetadataIntoOfflinePushEvent() throws Exception {
        OnlineRouteQueryService routeQueryRpc = mock(OnlineRouteQueryService.class);
        OnlineDispatcher onlineDispatcher = mock(OnlineDispatcher.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);

        when(routeQueryRpc.findByUser("userB")).thenReturn(List.of());

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                routeQueryRpc, null, onlineDispatcher, new OfflinePushEventProducer(queueAdapter),
                null, new OfflinePushEventFactory());
        Message m = message(true);
        m.getOptions().setNotification(true);
        m.setChatType(ChatType.NOTIFICATION);
        m.setContentType(ContentType.SYSTEM_NOTIFY);

        dispatcher.handle(m);

        ArgumentCaptor<byte[]> captor = ArgumentCaptor.forClass(byte[].class);
        verify(queueAdapter).send(eq(TopicNames.OFFLINE_PUSH), eq("userB"), captor.capture());
        OfflinePushEvent offlinePushEvent = ProtoOfflinePushEventMapper.parse(captor.getValue());
        assertEquals(true, offlinePushEvent.isNotification());
        assertEquals(ChatType.NOTIFICATION.getCode(), offlinePushEvent.getSessionType());
        assertEquals(ContentType.SYSTEM_NOTIFY.getCode(), offlinePushEvent.getContentType());
        assertEquals("userA", offlinePushEvent.getSenderId());
    }

    @Test
    @SuppressWarnings("unchecked")
    void dispatcherShouldPreferDirectRedisRouteReaderOverDubboRpc() {
        OnlineRouteQueryService routeQueryRpc = mock(OnlineRouteQueryService.class);
        OnlineDispatcher onlineDispatcher = mock(OnlineDispatcher.class);
        GatewayPushTransport directPush = mock(GatewayPushTransport.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        OnlineRouteService directReader = mock(OnlineRouteService.class);
        RouteSnapshot active = route("userB", "ios-1");
        active.setGatewayNode("node-a");
        active.setConnectionId("conn-1");
        active.setHeartbeatAt(System.currentTimeMillis());
        when(directReader.findByUser("userB")).thenReturn(List.of(active));
        when(directReader.findByUsers(any())).thenReturn(Map.of("userB", List.of(active)));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.pushDelivery(eq("node-a"), any(DispatchMessageReq.class)))
                .thenReturn(GatewayPushResult.delivered());

        ObjectProvider<OnlineRouteService> readerProvider = mock(ObjectProvider.class);
        when(readerProvider.getIfAvailable()).thenReturn(directReader);
        ObjectProvider<GatewayPushTransport> pushProvider = mock(ObjectProvider.class);
        when(pushProvider.getIfAvailable()).thenReturn(directPush);

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                routeQueryRpc,
                readerProvider,
                onlineDispatcher,
                new OfflinePushEventProducer(queueAdapter),
                pushProvider,
                new OfflinePushEventFactory());

        dispatcher.handle(message(true));

        verify(directPush).pushDelivery(eq("node-a"), any(DispatchMessageReq.class));
        verify(routeQueryRpc, never()).findByUser(any());
    }

    @Test
    void dispatcherShouldSyncOnlineSenderForPrivateMessageWithoutOfflinePush() {
        OnlineRouteQueryService routeQueryRpc = mock(OnlineRouteQueryService.class);
        OnlineDispatcher onlineDispatcher = mock(OnlineDispatcher.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);

        when(routeQueryRpc.findByUser("userB")).thenReturn(List.of(route("userB", "ios-b")));
        when(routeQueryRpc.findByUser("userA")).thenReturn(List.of(route("userA", "desk-a")));
        DispatchMessageResp dispatchResp = new DispatchMessageResp();
        dispatchResp.setResults(List.of(new DispatchResult("conn-1", true, "OK", "delivered")));
        when(onlineDispatcher.dispatchMessage(any())).thenReturn(dispatchResp);

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                routeQueryRpc, null, onlineDispatcher, new OfflinePushEventProducer(queueAdapter),
                null, new OfflinePushEventFactory());
        dispatcher.handle(message(true));

        ArgumentCaptor<DispatchMessageReq> captor = ArgumentCaptor.forClass(DispatchMessageReq.class);
        verify(onlineDispatcher, Mockito.times(2)).dispatchMessage(captor.capture());
        List<String> targetUsers = captor.getAllValues().stream().map(DispatchMessageReq::getUserId).toList();
        assertEquals(List.of("userB", "userA"), targetUsers);
        assertEquals(12L, captor.getAllValues().get(1).getPayload().getMsg().getSeq());
        verify(queueAdapter, never()).send(eq(TopicNames.OFFLINE_PUSH), any(), any(byte[].class));
    }

    @Test
    void dispatcherShouldNotFailPrimaryDeliveryWhenSenderSyncRouteThrows() {
        OnlineRouteQueryService routeQueryRpc = mock(OnlineRouteQueryService.class);
        OnlineDispatcher onlineDispatcher = mock(OnlineDispatcher.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);

        when(routeQueryRpc.findByUser("userB")).thenReturn(List.of(route("userB", "ios-b")));
        when(routeQueryRpc.findByUser("userA")).thenThrow(new IllegalStateException("sender route timeout"));
        DispatchMessageResp dispatchResp = new DispatchMessageResp();
        dispatchResp.setResults(List.of(new DispatchResult("conn-1", true, "OK", "delivered")));
        when(onlineDispatcher.dispatchMessage(any())).thenReturn(dispatchResp);

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                routeQueryRpc, null, onlineDispatcher, new OfflinePushEventProducer(queueAdapter),
                null, new OfflinePushEventFactory());
        dispatcher.handle(message(true));

        verify(onlineDispatcher, Mockito.times(1)).dispatchMessage(any(DispatchMessageReq.class));
        verify(queueAdapter, never()).send(eq(TopicNames.OFFLINE_PUSH), eq("userA"), any(byte[].class));
    }

    @Test
    void dispatcherShouldNotDuplicateSenderSyncForGroupMessage() {
        OnlineRouteQueryService routeQueryRpc = mock(OnlineRouteQueryService.class);
        OnlineDispatcher onlineDispatcher = mock(OnlineDispatcher.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);

        when(routeQueryRpc.findByUser("userB")).thenReturn(List.of(route("userB", "ios-b")));
        when(routeQueryRpc.findByUser("userA")).thenReturn(List.of(route("userA", "desk-a")));
        DispatchMessageResp dispatchResp = new DispatchMessageResp();
        dispatchResp.setResults(List.of(new DispatchResult("conn-1", true, "OK", "delivered")));
        when(onlineDispatcher.dispatchMessage(any())).thenReturn(dispatchResp);

        Message groupMsg = message(true);
        groupMsg.setChatType(ChatType.GROUP);
        groupMsg.setGroupId("group-1");

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                routeQueryRpc, null, onlineDispatcher, new OfflinePushEventProducer(queueAdapter),
                null, new OfflinePushEventFactory());
        dispatcher.handle(groupMsg);

        verify(onlineDispatcher, Mockito.times(1)).dispatchMessage(any(DispatchMessageReq.class));
        verify(routeQueryRpc, never()).findByUser("userA");
    }

    @Test
    @SuppressWarnings("unchecked")
    void dispatcherShouldFallbackWithoutRetryOnCircuitOpen() {
        OnlineRouteQueryService routeQueryRpc = mock(OnlineRouteQueryService.class);
        OnlineDispatcher onlineDispatcher = mock(OnlineDispatcher.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        AsyncGatewayPushTransport directPush = mock(AsyncGatewayPushTransport.class);
        ObjectProvider<OnlineRouteService> readerProvider = mock(ObjectProvider.class);
        ObjectProvider<GatewayPushTransport> pushProvider = mock(ObjectProvider.class);
        when(pushProvider.getIfAvailable()).thenReturn(directPush);

        RouteSnapshot route = route("userB", "ios-b");
        route.setGatewayNode("node-a");
        route.setConnectionId("conn-1");
        when(routeQueryRpc.findByUser("userB")).thenReturn(List.of(route));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.supportsBatchDelivery()).thenReturn(true);

        AtomicInteger attempts = new AtomicInteger();
        when(directPush.pushDeliveryAsync(eq("node-a"), any(DispatchMessageReq.class)))
                .thenAnswer(invocation -> {
                    attempts.incrementAndGet();
                    return CompletableFuture.completedFuture(
                            GatewayPushResult.fallback(GatewayPushFailureReason.CIRCUIT_OPEN));
                });

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                routeQueryRpc,
                readerProvider,
                onlineDispatcher,
                new OfflinePushEventProducer(queueAdapter),
                pushProvider,
                new OfflinePushEventFactory());

        dispatcher.handleBatch(List.of(message(false)));

        assertEquals(1, attempts.get());
        verify(queueAdapter, never()).send(any(), any(), any(byte[].class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void dispatcherShouldFallbackToOfflinePushWhenAllNodesReturnNoConn() {
        OnlineRouteQueryService routeQueryRpc = mock(OnlineRouteQueryService.class);
        OnlineDispatcher onlineDispatcher = mock(OnlineDispatcher.class);
        GatewayPushTransport directPush = mock(GatewayPushTransport.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        OnlineRouteService directReader = mock(OnlineRouteService.class);

        RouteSnapshot stale = route("userB", "ios-1");
        stale.setGatewayNode("node-a");
        stale.setConnectionId("conn-old");

        when(directReader.findByUsers(any())).thenReturn(Map.of("userB", List.of(stale)));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.pushDelivery(eq("node-a"), any(DispatchMessageReq.class)))
                .thenReturn(GatewayPushResult.noConn());

        ObjectProvider<OnlineRouteService> readerProvider = mock(ObjectProvider.class);
        when(readerProvider.getIfAvailable()).thenReturn(directReader);
        ObjectProvider<GatewayPushTransport> pushProvider = mock(ObjectProvider.class);
        when(pushProvider.getIfAvailable()).thenReturn(directPush);

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                routeQueryRpc,
                readerProvider,
                onlineDispatcher,
                new OfflinePushEventProducer(queueAdapter),
                pushProvider,
                new OfflinePushEventFactory());

        dispatcher.handle(message(true));

        verify(queueAdapter).send(eq(TopicNames.OFFLINE_PUSH), eq("userB"), any(byte[].class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void dispatcherShouldOfflineFallbackOnRetryableFailure() {
        OnlineRouteQueryService routeQueryRpc = mock(OnlineRouteQueryService.class);
        OnlineDispatcher onlineDispatcher = mock(OnlineDispatcher.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        AsyncGatewayPushTransport directPush = mock(AsyncGatewayPushTransport.class);
        OnlineRouteService directReader = mock(OnlineRouteService.class);
        ObjectProvider<OnlineRouteService> readerProvider = mock(ObjectProvider.class);
        ObjectProvider<GatewayPushTransport> pushProvider = mock(ObjectProvider.class);
        when(readerProvider.getIfAvailable()).thenReturn(directReader);
        when(pushProvider.getIfAvailable()).thenReturn(directPush);

        RouteSnapshot route = route("userB", "ios-b");
        route.setGatewayNode("node-a");
        route.setConnectionId("conn-1");
        when(directReader.findByUsers(any())).thenReturn(Map.of("userB", List.of(route)));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.supportsBatchDelivery()).thenReturn(true);

        AtomicInteger attempts = new AtomicInteger();
        when(directPush.pushDeliveryAsync(eq("node-a"), any(DispatchMessageReq.class)))
                .thenAnswer(invocation -> {
                    attempts.incrementAndGet();
                    return CompletableFuture.completedFuture(
                            GatewayPushResult.fallback(GatewayPushFailureReason.CIRCUIT_OPEN));
                });

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                routeQueryRpc,
                readerProvider,
                onlineDispatcher,
                new OfflinePushEventProducer(queueAdapter),
                pushProvider,
                new OfflinePushEventFactory());

        dispatcher.handleBatch(List.of(message(true)));

        assertEquals(1, attempts.get());
        verify(queueAdapter).send(eq(TopicNames.OFFLINE_PUSH), eq("userB"), any(byte[].class));
    }

    @Test
    void deliverBatchAsyncShouldUseDeliveryQueueSaturatedReasonWhenShardRejects() throws Exception {
        OnlineRouteQueryService routeQueryRpc = mock(OnlineRouteQueryService.class);
        OnlineDispatcher onlineDispatcher = mock(OnlineDispatcher.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        java.util.concurrent.ExecutorService rejectingExecutor = mock(java.util.concurrent.ExecutorService.class);
        Mockito.doThrow(new java.util.concurrent.RejectedExecutionException("shard full"))
                .when(rejectingExecutor).execute(any(Runnable.class));

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                routeQueryRpc, null, onlineDispatcher, new OfflinePushEventProducer(queueAdapter),
                null, new OfflinePushEventFactory(), rejectingExecutor);

        Message msg = message(true);
        msg.setConversationId("s:userA:userB");
        dispatcher.deliverBatchAsync(List.of(msg));

        ArgumentCaptor<byte[]> captor = ArgumentCaptor.forClass(byte[].class);
        verify(queueAdapter).send(eq(TopicNames.OFFLINE_PUSH), eq("userB"), captor.capture());
        OfflinePushEvent event = ProtoOfflinePushEventMapper.parse(captor.getValue());
        assertEquals(
                com.cheeseocean.im.common.api.enums.OfflinePushTriggerReason.DELIVERY_QUEUE_SATURATED,
                event.getTriggerReason());
    }

    @Test
    void deliverBatchAsyncShouldPreservePerConversationOrderAcrossShards() throws Exception {
        OnlineRouteQueryService routeQueryRpc = mock(OnlineRouteQueryService.class);
        OnlineDispatcher onlineDispatcher = mock(OnlineDispatcher.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);

        when(routeQueryRpc.findByUser("userB")).thenReturn(List.of(route("userB", "ios-1")));
        List<Long> observedSeqs = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        when(onlineDispatcher.dispatchMessage(any())).thenAnswer(inv -> {
            DispatchMessageReq req = inv.getArgument(0);
            observedSeqs.add(req.getPayload().getMsg().getSeq());
            DispatchMessageResp resp = new DispatchMessageResp();
            resp.setResults(List.of(new DispatchResult("conn-1", true, "OK", "delivered")));
            return resp;
        });

        java.util.concurrent.ExecutorService[] shards = new java.util.concurrent.ExecutorService[]{
                java.util.concurrent.Executors.newSingleThreadExecutor(),
                java.util.concurrent.Executors.newSingleThreadExecutor()
        };
        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                routeQueryRpc, null, onlineDispatcher, new OfflinePushEventProducer(queueAdapter),
                null, new OfflinePushEventFactory(), shards);
        try {
            for (long seq = 1; seq <= 5; seq++) {
                Message m = message(false);
                m.setConversationId("s:userA:userB");
                m.setServerMsgId("srv-" + seq);
                m.setSeq(seq);
                dispatcher.deliverBatchAsync(List.of(m));
            }
            dispatcher.shutdown();
            assertEquals(List.of(1L, 2L, 3L, 4L, 5L), observedSeqs);
        } finally {
            for (java.util.concurrent.ExecutorService shard : shards) {
                shard.shutdownNow();
            }
        }
    }

    private static Message message(boolean needOfflinePush) {
        MessageOptions options = new MessageOptions();
        options.setNeedOfflinePush(needOfflinePush);
        options.setNeedOnlinePush(true);

        Message message = new Message();
        message.setSeq(12L);
        message.setClientMsgId("client-1");
        message.setServerMsgId("server-1");
        message.setSenderId("userA");
        message.setReceiverId("userB");
        message.setChatType(ChatType.PRIVATE);
        message.setContentType(ContentType.TEXT);
        message.setContent("hello".getBytes(StandardCharsets.UTF_8));
        message.setSendTime(System.currentTimeMillis());
        message.setOptions(options);
        return message;
    }

    private static RouteSnapshot route(String userId, String deviceId) {
        RouteSnapshot route = new RouteSnapshot();
        route.setUserId(userId);
        route.setDeviceId(deviceId);
        return route;
    }
}
