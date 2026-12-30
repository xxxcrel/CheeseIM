package com.cheeseocean.im.postmaster.delivery;

import com.cheeseocean.im.common.api.dispatch.OnlineDispatcher;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.route.OnlineRouteQueryService;
import com.cheeseocean.im.common.core.gateway.AsyncGatewayPushTransport;
import com.cheeseocean.im.common.core.gateway.GatewayPushFailureReason;
import com.cheeseocean.im.common.core.gateway.GatewayPushResult;
import com.cheeseocean.im.common.core.gateway.GatewayPushTransport;
import com.cheeseocean.im.common.core.push.OfflinePushEventFactory;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import com.cheeseocean.im.postmaster.sender.OfflinePushEventProducer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class OnlineDeliveryDispatcherDirectPushTest {

    @Test
    void directDeliveredSkipsOfflinePush() {
        OnlineRouteQueryService routeQuery = mock(OnlineRouteQueryService.class);
        GatewayPushTransport directPush = mock(GatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);

        when(routeQuery.findByUser("u2")).thenReturn(List.of(route("u2", "c1", "gw-1")));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.pushDelivery(eq("gw-1"), any())).thenReturn(GatewayPushResult.delivered());

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                routeQuery,
                provider(null),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(directPush),
                new OfflinePushEventFactory());

        dispatcher.handle(message("m1", "u2"));

        verify(directPush).pushDelivery(eq("gw-1"), any());
        verify(offlineProducer, never()).publish(any(), any());
    }

    @Test
    void allNodesTerminalMissTriggersImmediateOfflinePush() {
        OnlineRouteQueryService routeQuery = mock(OnlineRouteQueryService.class);
        GatewayPushTransport directPush = mock(GatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);

        when(routeQuery.findByUser("u2")).thenReturn(List.of(route("u2", "c1", "gw-1")));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.pushDelivery(eq("gw-1"), any())).thenReturn(GatewayPushResult.noConn());

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                routeQuery,
                provider(null),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(directPush),
                new OfflinePushEventFactory());

        dispatcher.handle(message("m2", "u2"));

        verify(offlineProducer).publish(eq("u2"), any());
    }

    @Test
    void endpointMissingTriggersImmediateOfflinePushWithoutRetry() {
        OnlineRouteQueryService routeQuery = mock(OnlineRouteQueryService.class);
        GatewayPushTransport directPush = mock(GatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);

        when(routeQuery.findByUser("u2")).thenReturn(List.of(route("u2", "c1", "gw-dead")));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.pushDelivery(eq("gw-dead"), any()))
                .thenReturn(GatewayPushResult.fallback(GatewayPushFailureReason.ENDPOINT_MISSING));

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                routeQuery,
                provider(null),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(directPush),
                new OfflinePushEventFactory());

        dispatcher.handle(message("m3", "u2"));

        verify(offlineProducer).publish(eq("u2"), any());
    }

    @Test
    void transientTransportFailureFallsBackToOfflinePushWithoutThrowing() {
        OnlineRouteQueryService routeQuery = mock(OnlineRouteQueryService.class);
        GatewayPushTransport directPush = mock(GatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);

        when(routeQuery.findByUser("u2")).thenReturn(List.of(route("u2", "c1", "gw-1")));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.pushDelivery(eq("gw-1"), any()))
                .thenReturn(GatewayPushResult.fallback(GatewayPushFailureReason.TIMEOUT));

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                routeQuery,
                provider(null),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(directPush),
                new OfflinePushEventFactory());

        dispatcher.handle(message("m4", "u2"));

        verify(offlineProducer).publish(eq("u2"), any());
    }

    @Test
    void partialNodeSuccessWithBackpressureKeepsRoutesAndDoesNotRetryOrTriggerOfflinePush() {
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        GatewayPushTransport directPush = mock(GatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);

        when(routeReader.findByUsers(any())).thenReturn(Map.of("u2", List.of(
                route("u2", "c1", "gw-1"), route("u2", "c2", "gw-2"))));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.pushDelivery(eq("gw-1"), any()))
                .thenReturn(GatewayPushResult.fallback(GatewayPushFailureReason.TIMEOUT));
        when(directPush.pushDelivery(eq("gw-2"), any())).thenReturn(GatewayPushResult.delivered());

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                mock(OnlineRouteQueryService.class),
                provider(routeReader),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(directPush),
                new OfflinePushEventFactory());

        dispatcher.handle(message("m5", "u2"));

        Mockito.verifyNoInteractions(offlineProducer);
    }

    @Test
    void partialNodeSuccessWithMissingConnectionDoesNotTriggerOfflinePush() {
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        GatewayPushTransport directPush = mock(GatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);

        when(routeReader.findByUsers(any())).thenReturn(Map.of("u2", List.of(
                route("u2", "c1", "gw-1"), route("u2", "c2", "gw-2"))));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.pushDelivery(eq("gw-1"), any())).thenReturn(GatewayPushResult.noConn());
        when(directPush.pushDelivery(eq("gw-2"), any())).thenReturn(GatewayPushResult.delivered());

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                mock(OnlineRouteQueryService.class),
                provider(routeReader),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(directPush),
                new OfflinePushEventFactory());

        dispatcher.handle(message("m-single", "u2"));

        verify(directPush).pushDelivery(eq("gw-1"), any());
        verify(directPush).pushDelivery(eq("gw-2"), any());
        Mockito.verifyNoInteractions(offlineProducer);
    }

    @Test
    void partialNodeSuccessWithMissingEndpointDoesNotTriggerOfflinePushAfterBatchPush() {
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        AsyncGatewayPushTransport directPush = mock(AsyncGatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);

        when(routeReader.findByUsers(any())).thenReturn(Map.of("u2", List.of(
                route("u2", "c1", "gw-1"), route("u2", "c2", "gw-2"))));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.supportsBatchDelivery()).thenReturn(true);
        GatewayPushResult endpointMissing = GatewayPushResult.fallback(GatewayPushFailureReason.ENDPOINT_MISSING);
        when(directPush.pushDeliveryBatchAsync(eq("gw-1"), any())).thenReturn(
                CompletableFuture.completedFuture(List.of(endpointMissing, endpointMissing)));
        when(directPush.pushDeliveryBatchAsync(eq("gw-2"), any())).thenReturn(
                CompletableFuture.completedFuture(List.of(GatewayPushResult.delivered(), GatewayPushResult.delivered())));

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                mock(OnlineRouteQueryService.class),
                provider(routeReader),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(directPush),
                new OfflinePushEventFactory());

        dispatcher.deliverBatch(List.of(message("m-batch-1", "u2"), message("m-batch-2", "u2")));

        verify(directPush).pushDeliveryBatchAsync(eq("gw-1"), any());
        verify(directPush).pushDeliveryBatchAsync(eq("gw-2"), any());
        verify(directPush, never()).pushDeliveryAsync(any(), any());
        Mockito.verifyNoInteractions(offlineProducer);
    }

    @Test
    void batchDeliveryShouldBatchLookupRoutesAndPublishOfflineFallbacksInBatch() {
        OnlineRouteQueryService routeQuery = mock(OnlineRouteQueryService.class);
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        AsyncGatewayPushTransport directPush = mock(AsyncGatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);

        when(routeReader.findByUsers(any())).thenReturn(Map.of(
                "u2", List.of(route("u2", "c1", "gw-1")),
                "u3", List.of(),
                "u4", List.of(route("u4", "c4", "gw-1"))));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.pushDeliveryAsync(eq("gw-1"), any())).thenAnswer(inv -> {
            DispatchMessageReq req = inv.getArgument(1);
            if ("u4".equals(req.getUserId())) {
                return CompletableFuture.completedFuture(GatewayPushResult.noConn());
            }
            return CompletableFuture.completedFuture(GatewayPushResult.delivered());
        });

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                routeQuery,
                provider(routeReader),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(directPush),
                new OfflinePushEventFactory());

        dispatcher.deliverBatch(List.of(message("m1", "u2"), message("m2", "u3"), message("m3", "u4")));

        verify(routeReader).findByUsers(any());
        verify(offlineProducer).publishBatch(ArgumentMatchers.argThat(events ->
                events != null && events.size() == 2));
        verify(offlineProducer, never()).publish(any(), any());
    }

    @Test
    void partialBatchRetryableFailureCollectsOfflineFallbackWithoutBlockingOtherMessages() {
        OnlineRouteQueryService routeQuery = mock(OnlineRouteQueryService.class);
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        AsyncGatewayPushTransport directPush = mock(AsyncGatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);

        when(routeReader.findByUsers(any())).thenReturn(Map.of(
                "u-ok", List.of(route("u-ok", "c1", "gw-1")),
                "u-fail", List.of(route("u-fail", "c2", "gw-2"))));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.pushDeliveryAsync(eq("gw-1"), any()))
                .thenReturn(CompletableFuture.completedFuture(GatewayPushResult.delivered()));
        when(directPush.pushDeliveryAsync(eq("gw-2"), any()))
                .thenReturn(CompletableFuture.completedFuture(
                        GatewayPushResult.fallback(GatewayPushFailureReason.TIMEOUT)));

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                routeQuery,
                provider(routeReader),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(directPush),
                new OfflinePushEventFactory());

        dispatcher.deliverBatch(List.of(message("m-ok", "u-ok"), message("m-fail", "u-fail")));

        verify(offlineProducer).publish(eq("u-fail"), any());
    }

    @Test
    void sameNodeMultiDeviceAndSenderSyncShouldBeBatchedIntoSingleFrameCall() {
        OnlineRouteQueryService routeQuery = mock(OnlineRouteQueryService.class);
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        AsyncGatewayPushTransport directPush = mock(AsyncGatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);

        when(routeReader.findByUsers(any())).thenReturn(Map.of(
                "u2", List.of(route("u2", "c1", "gw-1"), route("u2", "c2", "gw-1"), route("u2", "c1", "gw-1")),
                "u1", List.of(route("u1", "c-sender", "gw-1")),
                "u-off", List.of()));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.supportsBatchDelivery()).thenReturn(true);
        when(directPush.pushDeliveryBatchAsync(eq("gw-1"), any())).thenAnswer(inv -> {
            List<DispatchMessageReq> reqs = inv.getArgument(1);
            return CompletableFuture.completedFuture(
                    reqs.stream().map(ignored -> GatewayPushResult.delivered()).toList());
        });

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                routeQuery,
                provider(routeReader),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(directPush),
                new OfflinePushEventFactory());

        dispatcher.deliverBatch(List.of(message("m1", "u2"), message("m2", "u-off")));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<DispatchMessageReq>> batchCaptor = ArgumentCaptor.forClass(List.class);
        verify(directPush, Mockito.times(1)).pushDeliveryBatchAsync(eq("gw-1"), batchCaptor.capture());
        verify(directPush, never()).pushDeliveryAsync(any(), any());
        List<DispatchMessageReq> reqs = batchCaptor.getValue();
        Assertions.assertEquals(3, reqs.size());
        Assertions.assertEquals("u2", reqs.get(0).getUserId());
        Assertions.assertEquals(List.of("c1", "c2"), reqs.get(0).getConnectionIds());
        Assertions.assertEquals("m1", reqs.get(0).getPayload().getDeliveryId());
        Assertions.assertEquals("u1", reqs.get(1).getUserId());
        Assertions.assertEquals(List.of("c-sender"), reqs.get(1).getConnectionIds());
        Assertions.assertEquals("m1", reqs.get(1).getPayload().getDeliveryId());
        Assertions.assertEquals("u1", reqs.get(2).getUserId());
        Assertions.assertEquals(List.of("c-sender"), reqs.get(2).getConnectionIds());
        Assertions.assertEquals("m2", reqs.get(2).getPayload().getDeliveryId());
        verify(offlineProducer, Mockito.times(1)).publish(eq("u-off"), any());
    }

    @Test
    void groupBatchShouldLookupRoutesOnceAcrossTwentyMessagesAndTwoHundredMembers() {
        OnlineRouteQueryService routeQuery = mock(OnlineRouteQueryService.class);
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        AsyncGatewayPushTransport directPush = mock(AsyncGatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);

        List<String> memberIds = new ArrayList<>(200);
        Map<String, List<RouteSnapshot>> routesByUser = new LinkedHashMap<>();
        for (int i = 0; i < 200; i++) {
            String memberId = "m-" + i;
            memberIds.add(memberId);
            if (i < 150) {
                routesByUser.put(memberId, List.of(route(memberId, "c-" + i, i % 2 == 0 ? "gw-1" : "gw-2")));
            } else {
                routesByUser.put(memberId, List.of());
            }
        }
        List<Message> templates = new ArrayList<>(20);
        for (int i = 0; i < 20; i++) {
            Message msg = message("g-msg-" + i, "");
            msg.setChatType(ChatType.GROUP);
            msg.setGroupId("grp-200");
            msg.setSeq(i + 1L);
            templates.add(msg);
        }

        when(routeReader.findByUsers(any())).thenReturn(routesByUser);
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.supportsBatchDelivery()).thenReturn(true);
        AtomicInteger totalPushed = new AtomicInteger();
        when(directPush.pushDeliveryBatchAsync(any(), any())).thenAnswer(inv -> {
            List<DispatchMessageReq> reqs = inv.getArgument(1);
            totalPushed.addAndGet(reqs.size());
            return CompletableFuture.completedFuture(
                    reqs.stream().map(ignored -> GatewayPushResult.delivered()).toList());
        });

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                routeQuery,
                provider(routeReader),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(directPush),
                new OfflinePushEventFactory());

        dispatcher.deliverGroupBatch(templates, memberIds);

        // 20 条群消息 × 200 成员仅查询 1 次 Redis 在线路由
        verify(routeReader, Mockito.times(1)).findByUsers(any());
        // 150 在线成员 × 20 消息 = 3000 条直推
        Assertions.assertEquals(3_000, totalPushed.get());
        // 50 离线成员 × 20 消息 = 1000 条离线推送
        verify(offlineProducer, Mockito.times(1)).publishBatch(ArgumentMatchers.argThat(events ->
                events != null && events.size() == 1_000));
    }

    @Test
    void deliverBatchAsyncShouldSwallowDownstreamRuntimeExceptionWithoutThrowingToCaller() {
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        when(routeReader.findByUsers(any())).thenThrow(new IllegalStateException("redis timeout"));
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                mock(OnlineRouteQueryService.class),
                provider(routeReader),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(null),
                new OfflinePushEventFactory());

        Assertions.assertDoesNotThrow(() ->
                dispatcher.deliverBatchAsync(List.of(message("m-err-1", "u2"), message("m-err-2", "u3"))));
    }

    @Test
    void deliverBatchAsyncShouldFallbackToOfflineWithoutBlockingWhenQueueIsSaturated() {
        io.micrometer.core.instrument.simple.SimpleMeterRegistry registry =
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        io.micrometer.core.instrument.Metrics.addRegistry(registry);
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);
        ExecutorService saturatedPool = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(1),
                new ThreadPoolExecutor.AbortPolicy());
        java.util.concurrent.CountDownLatch gate = new java.util.concurrent.CountDownLatch(1);
        AtomicBoolean saturatedTaskRan = new AtomicBoolean(false);
        try {
            saturatedPool.execute(() -> {
                try {
                    gate.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
            saturatedPool.execute(() -> saturatedTaskRan.set(true));

            OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                    mock(OnlineRouteQueryService.class),
                    provider(routeReader),
                    mock(OnlineDispatcher.class),
                    offlineProducer,
                    provider(null),
                    new OfflinePushEventFactory(),
                    saturatedPool);

            Assertions.assertDoesNotThrow(() ->
                    dispatcher.deliverBatchAsync(List.of(message("m-sat-1", "u2"), message("m-sat-2", "u3"))));
            verify(offlineProducer, Mockito.times(1)).publishBatch(ArgumentMatchers.argThat(events ->
                    events != null && events.size() == 2));
            Assertions.assertEquals(1.0,
                    registry.get("cheeseim.delivery.retry")
                            .tag("reason", "queue_saturated")
                            .tag("action", "offline_fallback")
                            .counter().count());
        } finally {
            gate.countDown();
            saturatedPool.shutdownNow();
            io.micrometer.core.instrument.Metrics.removeRegistry(registry);
            registry.close();
        }
    }

    private static RouteSnapshot route(String userId, String connId, String nodeId) {
        RouteSnapshot route = new RouteSnapshot();
        route.setUserId(userId);
        route.setConnectionId(connId);
        route.setGatewayNode(nodeId);
        return route;
    }

    private static Message message(String id, String receiverId) {
        Message message = new Message();
        message.setServerMsgId(id);
        message.setSenderId("u1");
        message.setReceiverId(receiverId);
        message.setChatType(ChatType.PRIVATE);
        message.setContentType(ContentType.TEXT);
        message.setSeq(1L);
        MessageOptions options = new MessageOptions();
        options.setNeedOfflinePush(true);
        message.setOptions(options);
        return message;
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }
}
