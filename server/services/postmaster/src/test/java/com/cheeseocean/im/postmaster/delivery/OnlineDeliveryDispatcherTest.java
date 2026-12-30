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
import com.cheeseocean.im.common.api.enums.OfflinePushTriggerReason;
import com.cheeseocean.im.common.api.event.OfflinePushEvent;
import com.cheeseocean.im.common.api.protocol.ProtoOfflinePushEventMapper;
import com.cheeseocean.im.common.api.route.OnlineRouteQueryService;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.gateway.AsyncGatewayPushTransport;
import com.cheeseocean.im.common.core.gateway.GatewayPushFailureReason;
import com.cheeseocean.im.common.core.gateway.GatewayPushResult;
import com.cheeseocean.im.common.core.gateway.GatewayPushTransport;
import com.cheeseocean.im.common.core.push.OfflinePushEventFactory;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import com.cheeseocean.im.postmaster.sender.OfflinePushEventProducer;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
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

    @Test
    @SuppressWarnings("unchecked")
    void shardWorkerShouldCoalesceHighCardinalityMessagesIntoBatchedHandleBatchCalls() throws Exception {
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        AsyncGatewayPushTransport directPush = mock(AsyncGatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);

        CountDownLatch firstBatchEntered = new CountDownLatch(1);
        CountDownLatch releaseFirstBatch = new CountDownLatch(1);
        AtomicInteger routeLookupCalls = new AtomicInteger();
        List<Integer> observedPushBatchSizes = Collections.synchronizedList(new ArrayList<>());

        when(routeReader.findByUsers(any())).thenAnswer(inv -> {
            Collection<String> users = inv.getArgument(0);
            if (routeLookupCalls.incrementAndGet() == 1) {
                firstBatchEntered.countDown();
                releaseFirstBatch.await(5, TimeUnit.SECONDS);
            }
            Map<String, List<RouteSnapshot>> routes = new LinkedHashMap<>();
            for (String userId : users) {
                if (userId.startsWith("recv-")) {
                    RouteSnapshot snap = route(userId, "dev-" + userId);
                    snap.setGatewayNode("gw-1");
                    snap.setConnectionId("conn-" + userId);
                    routes.put(userId, List.of(snap));
                } else {
                    routes.put(userId, List.of());
                }
            }
            return routes;
        });
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.supportsBatchDelivery()).thenReturn(true);
        when(directPush.pushDeliveryAsync(eq("gw-1"), any())).thenAnswer(inv -> {
            observedPushBatchSizes.add(1);
            return CompletableFuture.completedFuture(GatewayPushResult.delivered());
        });
        when(directPush.pushDeliveryBatchAsync(eq("gw-1"), any())).thenAnswer(inv -> {
            List<DispatchMessageReq> reqs = inv.getArgument(1);
            observedPushBatchSizes.add(reqs.size());
            return CompletableFuture.completedFuture(
                    reqs.stream().map(ignored -> GatewayPushResult.delivered()).toList());
        });

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                mock(OnlineRouteQueryService.class),
                provider(routeReader),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(directPush),
                new OfflinePushEventFactory(),
                1,
                64,
                16);
        try {
            dispatcher.deliverBatchAsync(List.of(conversationMessage("conv-0", "send-0", "recv-0", 1L, false)));
            assertTrue(firstBatchEntered.await(5, TimeUnit.SECONDS));

            List<Message> burst = new ArrayList<>(20);
            for (int i = 1; i <= 20; i++) {
                burst.add(conversationMessage("conv-" + i, "send-" + i, "recv-" + i, 1L, false));
            }
            dispatcher.deliverBatchAsync(burst);
            assertEquals(20L, dispatcher.totalQueuedMessages());
            assertEquals(64L, dispatcher.totalQueueCapacity());

            releaseFirstBatch.countDown();
            dispatcher.shutdown();

            // 1 条预热 + 16 条合批 + 4 条余量 = 仅 3 次批量查路由与 3 次直推（而非 21 次）
            assertEquals(3, routeLookupCalls.get());
            assertEquals(List.of(1, 16, 4), observedPushBatchSizes);
            verify(offlineProducer, never()).publish(any(), any());
            verify(offlineProducer, never()).publishBatch(any());
        } finally {
            releaseFirstBatch.countDown();
            dispatcher.shutdown();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void shardWorkerShouldPreserveStrictPerConversationFifoOrder() {
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        AsyncGatewayPushTransport directPush = mock(AsyncGatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);

        when(routeReader.findByUsers(any())).thenAnswer(inv -> {
            Collection<String> users = inv.getArgument(0);
            Map<String, List<RouteSnapshot>> routes = new LinkedHashMap<>();
            for (String userId : users) {
                if ("recv-a".equals(userId) || "recv-b".equals(userId)) {
                    RouteSnapshot snap = route(userId, "dev-" + userId);
                    snap.setGatewayNode("gw-1");
                    snap.setConnectionId("conn-" + userId);
                    routes.put(userId, List.of(snap));
                } else {
                    routes.put(userId, List.of());
                }
            }
            return routes;
        });
        List<Long> convASeqs = Collections.synchronizedList(new ArrayList<>());
        List<Long> convBSeqs = Collections.synchronizedList(new ArrayList<>());
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.supportsBatchDelivery()).thenReturn(true);
        when(directPush.pushDeliveryAsync(eq("gw-1"), any())).thenAnswer(inv -> {
            DispatchMessageReq req = inv.getArgument(1);
            recordSeq(req, convASeqs, convBSeqs);
            return CompletableFuture.completedFuture(GatewayPushResult.delivered());
        });
        when(directPush.pushDeliveryBatchAsync(eq("gw-1"), any())).thenAnswer(inv -> {
            List<DispatchMessageReq> reqs = inv.getArgument(1);
            for (DispatchMessageReq req : reqs) {
                recordSeq(req, convASeqs, convBSeqs);
            }
            return CompletableFuture.completedFuture(
                    reqs.stream().map(ignored -> GatewayPushResult.delivered()).toList());
        });

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                mock(OnlineRouteQueryService.class),
                provider(routeReader),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(directPush),
                new OfflinePushEventFactory(),
                4,
                128,
                8);
        try {
            List<Long> expected = new ArrayList<>(20);
            for (long seq = 1; seq <= 20; seq++) {
                expected.add(seq);
                dispatcher.deliverBatchAsync(List.of(
                        conversationMessage("s:send-a:recv-a", "send-a", "recv-a", seq, false),
                        conversationMessage("s:send-b:recv-b", "send-b", "recv-b", seq, false)));
            }
            dispatcher.shutdown();
            assertEquals(expected, convASeqs);
            assertEquals(expected, convBSeqs);
        } finally {
            dispatcher.shutdown();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void shardWorkerQueueSaturationShouldBatchOverflowOncePerBatchAndRateLimitWarn() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Metrics.addRegistry(registry);
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);

        CountDownLatch bothShardsBusy = new CountDownLatch(2);
        CountDownLatch releaseWorkers = new CountDownLatch(1);
        when(routeReader.findByUsers(any())).thenAnswer(inv -> {
            bothShardsBusy.countDown();
            releaseWorkers.await(5, TimeUnit.SECONDS);
            return Map.of();
        });

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                mock(OnlineRouteQueryService.class),
                provider(routeReader),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(null),
                new OfflinePushEventFactory(),
                2,
                1,
                4);
        try {
            // "conv-0" 与 "conv-1" 的 hashCode 奇偶相反，必然分别命中分片 0 与分片 1
            dispatcher.deliverBatchAsync(List.of(
                    conversationMessage("conv-0", "s0", "r0", 1L, false),
                    conversationMessage("conv-1", "s1", "r1", 1L, false)));
            assertTrue(bothShardsBusy.await(5, TimeUnit.SECONDS));

            // 两个分片容量各 1，本批 6 条（每分片 3 条）将各入队 1 条、共溢出 4 条并合并为单次离线批推
            dispatcher.deliverBatchAsync(List.of(
                    conversationMessage("conv-0", "s0", "r-q0", 2L, true),
                    conversationMessage("conv-1", "s1", "r-q1", 2L, true),
                    conversationMessage("conv-0", "s0", "r-ov0", 3L, true),
                    conversationMessage("conv-1", "s1", "r-ov1", 3L, true),
                    conversationMessage("conv-0", "s0", "r-ov2", 4L, true),
                    conversationMessage("conv-1", "s1", "r-ov3", 4L, true)));

            // 1 秒窗口内再次连续溢出 3 批，应触发告警限频计数（不刷屏）
            for (int round = 0; round < 3; round++) {
                dispatcher.deliverBatchAsync(List.of(
                        conversationMessage("conv-0", "s0", "r-sup-a-" + round, 10L + round, true),
                        conversationMessage("conv-1", "s1", "r-sup-b-" + round, 10L + round, true)));
            }

            ArgumentCaptor<List<KeyedMessage<OfflinePushEvent>>> batchCaptor = ArgumentCaptor.forClass(List.class);
            verify(offlineProducer, Mockito.times(4)).publishBatch(batchCaptor.capture());
            verify(offlineProducer, never()).publish(any(), any());
            assertEquals(4, batchCaptor.getAllValues().get(0).size());
            for (KeyedMessage<OfflinePushEvent> item : batchCaptor.getAllValues().get(0)) {
                assertEquals(OfflinePushTriggerReason.DELIVERY_QUEUE_SATURATED, item.payload().getTriggerReason());
            }
            assertEquals(3L, dispatcher.suppressedSaturatedWarnCount());
            assertEquals(4.0, registry.get("cheeseim.delivery.retry")
                    .tags("reason", "queue_saturated", "action", "offline_fallback")
                    .counter().count());
        } finally {
            releaseWorkers.countDown();
            dispatcher.shutdown();
            Metrics.removeRegistry(registry);
            registry.close();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void gracefulShutdownShouldDrainQueuedMessagesWithoutAbortingMidDrain() throws Exception {
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        AsyncGatewayPushTransport directPush = mock(AsyncGatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);

        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger routeCalls = new AtomicInteger();
        AtomicInteger deliveredCount = new AtomicInteger();

        when(routeReader.findByUsers(any())).thenAnswer(inv -> {
            if (routeCalls.incrementAndGet() == 1) {
                firstStarted.countDown();
                releaseFirst.await(5, TimeUnit.SECONDS);
            }
            Collection<String> users = inv.getArgument(0);
            Map<String, List<RouteSnapshot>> routes = new LinkedHashMap<>();
            for (String userId : users) {
                if (userId.startsWith("recv-")) {
                    RouteSnapshot snap = route(userId, "dev-" + userId);
                    snap.setGatewayNode("gw-1");
                    snap.setConnectionId("conn-" + userId);
                    routes.put(userId, List.of(snap));
                } else {
                    routes.put(userId, List.of());
                }
            }
            return routes;
        });
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.supportsBatchDelivery()).thenReturn(true);
        when(directPush.pushDeliveryAsync(eq("gw-1"), any())).thenAnswer(inv -> {
            deliveredCount.incrementAndGet();
            return CompletableFuture.completedFuture(GatewayPushResult.delivered());
        });
        when(directPush.pushDeliveryBatchAsync(eq("gw-1"), any())).thenAnswer(inv -> {
            List<DispatchMessageReq> reqs = inv.getArgument(1);
            deliveredCount.addAndGet(reqs.size());
            return CompletableFuture.completedFuture(
                    reqs.stream().map(ignored -> GatewayPushResult.delivered()).toList());
        });

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                mock(OnlineRouteQueryService.class),
                provider(routeReader),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(directPush),
                new OfflinePushEventFactory(),
                1,
                32,
                8);
        try {
            dispatcher.deliverBatchAsync(List.of(conversationMessage("conv-0", "send-0", "recv-0", 1L, true)));
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS));

            List<Message> queued = new ArrayList<>(10);
            for (int i = 1; i <= 10; i++) {
                queued.add(conversationMessage("conv-" + i, "send-" + i, "recv-" + i, 1L, true));
            }
            dispatcher.deliverBatchAsync(queued);

            Thread releaser = new Thread(() -> {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (dispatcher.isAccepting() && System.nanoTime() < deadline) {
                    Thread.onSpinWait();
                }
                releaseFirst.countDown();
            });
            releaser.setDaemon(true);
            releaser.start();

            dispatcher.awaitFlush(Duration.ofSeconds(5));

            assertEquals(11, deliveredCount.get());
            assertEquals(0L, dispatcher.totalQueuedMessages());
            verify(offlineProducer, never()).publish(any(), any());
            verify(offlineProducer, never()).publishBatch(any());
        } finally {
            releaseFirst.countDown();
            dispatcher.shutdown();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void gracefulShutdownTimeoutShouldFallbackUndrainedMessagesToOfflinePush() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Metrics.addRegistry(registry);
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);

        CountDownLatch stuckStarted = new CountDownLatch(1);
        CountDownLatch unblockStuck = new CountDownLatch(1);
        when(routeReader.findByUsers(any())).thenAnswer(inv -> {
            stuckStarted.countDown();
            try {
                unblockStuck.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            return Map.of();
        });

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                mock(OnlineRouteQueryService.class),
                provider(routeReader),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(null),
                new OfflinePushEventFactory(),
                1,
                32,
                4);
        try {
            dispatcher.deliverBatchAsync(List.of(conversationMessage("conv-0", "send-0", "recv-0", 1L, false)));
            assertTrue(stuckStarted.await(5, TimeUnit.SECONDS));

            List<Message> queued = new ArrayList<>(5);
            for (int i = 1; i <= 5; i++) {
                queued.add(conversationMessage("conv-" + i, "send-" + i, "recv-" + i, 1L, true));
            }
            dispatcher.deliverBatchAsync(queued);

            dispatcher.awaitFlush(Duration.ofMillis(120));

            ArgumentCaptor<List<KeyedMessage<OfflinePushEvent>>> batchCaptor = ArgumentCaptor.forClass(List.class);
            verify(offlineProducer, Mockito.times(1)).publishBatch(batchCaptor.capture());
            assertEquals(5, batchCaptor.getValue().size());
            for (KeyedMessage<OfflinePushEvent> item : batchCaptor.getValue()) {
                assertEquals(OfflinePushTriggerReason.DELIVERY_QUEUE_SATURATED, item.payload().getTriggerReason());
            }
            assertEquals(1.0, registry.get("cheeseim.delivery.retry")
                    .tags("reason", "shutdown_undrained", "action", "offline_fallback")
                    .counter().count());

            // 停机后再提交的消息也不得静默丢弃，直接转离线兜底
            dispatcher.deliverBatchAsync(List.of(conversationMessage("conv-after", "send-after", "recv-after", 1L, true)));
            verify(offlineProducer, Mockito.times(1)).publish(eq("recv-after"), any());
        } finally {
            unblockStuck.countDown();
            dispatcher.shutdown();
            Metrics.removeRegistry(registry);
            registry.close();
        }
    }

    private static void recordSeq(DispatchMessageReq req, List<Long> convASeqs, List<Long> convBSeqs) {
        if ("recv-a".equals(req.getUserId())) {
            convASeqs.add(req.getPayload().getMsg().getSeq());
        } else if ("recv-b".equals(req.getUserId())) {
            convBSeqs.add(req.getPayload().getMsg().getSeq());
        }
    }

    private static Message conversationMessage(
            String conversationId,
            String senderId,
            String receiverId,
            long seq,
            boolean needOfflinePush) {
        Message message = message(needOfflinePush);
        message.setConversationId(conversationId);
        message.setSenderId(senderId);
        message.setReceiverId(receiverId);
        message.setServerMsgId("srv-" + conversationId + "-" + seq);
        message.setClientMsgId("cli-" + conversationId + "-" + seq);
        message.setSeq(seq);
        return message;
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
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
