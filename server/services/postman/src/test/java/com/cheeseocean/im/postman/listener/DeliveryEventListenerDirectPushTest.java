package com.cheeseocean.im.postman.listener;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.protocol.QueueMessageMapper;
import com.cheeseocean.im.common.api.route.OnlineRouteQueryService;
import com.cheeseocean.im.common.api.dispatch.OnlineDispatcher;
import com.cheeseocean.im.common.core.gateway.AsyncGatewayPushTransport;
import com.cheeseocean.im.common.core.gateway.GatewayPushFailureReason;
import com.cheeseocean.im.common.core.gateway.GatewayPushResult;
import com.cheeseocean.im.common.core.gateway.GatewayPushTransport;
import com.cheeseocean.im.common.core.push.OfflinePushEventFactory;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import com.cheeseocean.im.postman.sender.OfflinePushEventProducer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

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
class DeliveryEventListenerDirectPushTest {

    @Test
    void directDeliveredSkipsOfflinePush() {
        OnlineRouteQueryService routeQuery = mock(OnlineRouteQueryService.class);
        GatewayPushTransport directPush = mock(GatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);

        when(routeQuery.findByUser("u2")).thenReturn(List.of(route("u2", "c1", "gw-1")));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.pushDelivery(eq("gw-1"), any())).thenReturn(GatewayPushResult.delivered());

        DeliveryEventListener listener = new DeliveryEventListener(
                routeQuery,
                provider(null),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(directPush),
                new OfflinePushEventFactory(),
                null);

        listener.handle(message("m1", "u2"));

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

        DeliveryEventListener listener = new DeliveryEventListener(
                routeQuery,
                provider(null),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(directPush),
                new OfflinePushEventFactory(),
                null);

        listener.handle(message("m2", "u2"));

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

        DeliveryEventListener listener = new DeliveryEventListener(
                routeQuery,
                provider(null),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(directPush),
                new OfflinePushEventFactory(),
                null);

        listener.handle(message("m3", "u2"));

        verify(offlineProducer).publish(eq("u2"), any());
    }

    @Test
    void transientTransportFailureThrowsForQueueRetry() {
        OnlineRouteQueryService routeQuery = mock(OnlineRouteQueryService.class);
        GatewayPushTransport directPush = mock(GatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);

        when(routeQuery.findByUser("u2")).thenReturn(List.of(route("u2", "c1", "gw-1")));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.pushDelivery(eq("gw-1"), any()))
                .thenReturn(GatewayPushResult.fallback(GatewayPushFailureReason.TIMEOUT));

        DeliveryEventListener listener = new DeliveryEventListener(
                routeQuery,
                provider(null),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(directPush),
                new OfflinePushEventFactory(),
                null);

        assertThrows(IllegalStateException.class, () -> listener.handle(message("m4", "u2")));
        verify(offlineProducer, never()).publish(any(), any());
    }

    @Test
    void partialNodeSuccessWithBackpressureKeepsRoutesAndDoesNotRetryOrTriggerOfflinePush() {
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        GatewayPushTransport directPush = mock(GatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);

        when(routeReader.findByUsers(any())).thenReturn(Map.of("u2", List.of(
                route("u2", "c1", "gw-1"), route("u2", "c2", "gw-2"))));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.pushDelivery(eq("gw-1"), any()))
                .thenReturn(GatewayPushResult.fallback(GatewayPushFailureReason.TIMEOUT));
        when(directPush.pushDelivery(eq("gw-2"), any())).thenReturn(GatewayPushResult.delivered());

        DeliveryEventListener listener = new DeliveryEventListener(
                mock(OnlineRouteQueryService.class),
                provider(routeReader),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(directPush),
                new OfflinePushEventFactory(),
                provider(queueAdapter));

        listener.handle(message("m5", "u2"));

        verify(routeReader, never()).invalidateLocalRoutes(any());
        verify(routeReader, never()).findByUsersFresh(any());
        Mockito.verifyNoInteractions(offlineProducer, queueAdapter);
    }

    @Test
    void partialNodeSuccessWithMissingConnectionEvictsRoutesAfterSinglePush() {
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        GatewayPushTransport directPush = mock(GatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);

        when(routeReader.findByUsers(any())).thenReturn(Map.of("u2", List.of(
                route("u2", "c1", "gw-1"), route("u2", "c2", "gw-2"))));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.pushDelivery(eq("gw-1"), any())).thenReturn(GatewayPushResult.noConn());
        when(directPush.pushDelivery(eq("gw-2"), any())).thenReturn(GatewayPushResult.delivered());

        DeliveryEventListener listener = new DeliveryEventListener(
                mock(OnlineRouteQueryService.class),
                provider(routeReader),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(directPush),
                new OfflinePushEventFactory(),
                provider(queueAdapter));

        listener.handle(message("m-single", "u2"));

        verify(routeReader).invalidateLocalRoutes(Set.of("u2"));
        verify(routeReader, never()).findByUsersFresh(any());
        verify(directPush).pushDelivery(eq("gw-1"), any());
        verify(directPush).pushDelivery(eq("gw-2"), any());
        Mockito.verifyNoInteractions(offlineProducer, queueAdapter);
    }

    @Test
    void partialNodeSuccessWithMissingEndpointEvictsRoutesOnceAfterBatchPush() {
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        AsyncGatewayPushTransport directPush = mock(AsyncGatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);

        when(routeReader.findByUsers(any())).thenReturn(Map.of("u2", List.of(
                route("u2", "c1", "gw-1"), route("u2", "c2", "gw-2"))));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.supportsBatchDelivery()).thenReturn(true);
        GatewayPushResult endpointMissing = GatewayPushResult.fallback(GatewayPushFailureReason.ENDPOINT_MISSING);
        when(directPush.pushDeliveryBatchAsync(eq("gw-1"), any())).thenReturn(
                CompletableFuture.completedFuture(List.of(endpointMissing, endpointMissing)));
        when(directPush.pushDeliveryBatchAsync(eq("gw-2"), any())).thenReturn(
                CompletableFuture.completedFuture(List.of(GatewayPushResult.delivered(), GatewayPushResult.delivered())));

        DeliveryEventListener listener = new DeliveryEventListener(
                mock(OnlineRouteQueryService.class),
                provider(routeReader),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(directPush),
                new OfflinePushEventFactory(),
                provider(queueAdapter));

        listener.onBatch(List.of(message("m-batch-1", "u2"), message("m-batch-2", "u2")));

        verify(routeReader).invalidateLocalRoutes(Set.of("u2"));
        verify(routeReader, never()).findByUsersFresh(any());
        verify(directPush).pushDeliveryBatchAsync(eq("gw-1"), any());
        verify(directPush).pushDeliveryBatchAsync(eq("gw-2"), any());
        verify(directPush, never()).pushDeliveryAsync(any(), any());
        Mockito.verifyNoInteractions(offlineProducer, queueAdapter);
    }

    @Test
    void batchDeliveryShouldBatchLookupRoutesAndPublishOfflineFallbacksInBatch() {
        OnlineRouteQueryService routeQuery = mock(OnlineRouteQueryService.class);
        OnlineRouteService routeReader =
                mock(OnlineRouteService.class);
        AsyncGatewayPushTransport directPush =
                mock(AsyncGatewayPushTransport.class);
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

        DeliveryEventListener listener = new DeliveryEventListener(
                routeQuery,
                provider(routeReader),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(directPush),
                new OfflinePushEventFactory(),
                null);

        listener.onBatch(List.of(message("m1", "u2"), message("m2", "u3"), message("m3", "u4")));

        verify(routeReader).findByUsers(any());
        verify(offlineProducer).publishBatch(ArgumentMatchers.argThat(events ->
                events != null && events.size() == 2));
        verify(offlineProducer, never()).publish(any(), any());
    }

    @Test
    void partialFailureRequeueShouldStopAfterMaxAttemptsAndFallbackToOfflinePush() {
        OnlineRouteQueryService routeQuery = mock(OnlineRouteQueryService.class);
        OnlineRouteService routeReader =
                mock(OnlineRouteService.class);
        AsyncGatewayPushTransport directPush =
                mock(AsyncGatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);
        QueueAdapter queueAdapter =
                mock(QueueAdapter.class);

        when(routeReader.findByUsers(any())).thenReturn(Map.of(
                "u-ok", List.of(route("u-ok", "c1", "gw-1")),
                "u-fail", List.of(route("u-fail", "c2", "gw-2"))));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.pushDeliveryAsync(eq("gw-1"), any()))
                .thenReturn(CompletableFuture.completedFuture(GatewayPushResult.delivered()));
        when(directPush.pushDeliveryAsync(eq("gw-2"), any()))
                .thenReturn(CompletableFuture.completedFuture(
                        GatewayPushResult.fallback(GatewayPushFailureReason.TIMEOUT)));

        DeliveryEventListener listener = new DeliveryEventListener(
                routeQuery,
                provider(routeReader),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(directPush),
                new OfflinePushEventFactory(),
                provider(queueAdapter));

        // 达到最大重投上限（3 次）的消息不再重投回 DELIVERY，转为离线推送兜底。
        Message exhaustedMsg = message("m-exhausted", "u-fail");
        exhaustedMsg.setAttributes(new HashMap<>(Map.of("_cheeseim_delivery_retry_count", "3")));

        listener.onBatch(List.of(message("m-ok", "u-ok"), exhaustedMsg));

        verify(queueAdapter, never()).send(any(), any(), any());
        verify(queueAdapter, never()).sendBatch(any(), any());
        verify(offlineProducer).publish(eq("u-fail"), any());
    }

    @Test
    void partialFailureRequeueShouldFailBatchWhenQueuePublishFailsAndStripInternalAttrOnDelivery() throws Exception {
        OnlineRouteQueryService routeQuery = mock(OnlineRouteQueryService.class);
        OnlineRouteService routeReader =
                mock(OnlineRouteService.class);
        AsyncGatewayPushTransport directPush =
                mock(AsyncGatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);
        QueueAdapter queueAdapter =
                mock(QueueAdapter.class);

        when(routeReader.findByUsers(any())).thenReturn(Map.of(
                "u-fail", List.of(route("u-fail", "c2", "gw-2"))));
        when(directPush.isAvailable()).thenReturn(true);
        ArgumentCaptor<DispatchMessageReq> reqCaptor =
                ArgumentCaptor.forClass(DispatchMessageReq.class);
        when(directPush.pushDeliveryAsync(eq("gw-2"), reqCaptor.capture()))
                .thenReturn(CompletableFuture.completedFuture(
                        GatewayPushResult.fallback(GatewayPushFailureReason.TIMEOUT)));
        Mockito.doThrow(new IllegalStateException("broker down"))
                .when(queueAdapter).send(any(), any(), any());

        java.util.concurrent.atomic.AtomicLong sleptMs = new java.util.concurrent.atomic.AtomicLong();
        DeliveryEventListener listener = new DeliveryEventListener(
                routeQuery,
                provider(routeReader),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(directPush),
                new OfflinePushEventFactory(),
                provider(queueAdapter)) {
            @Override
            void sleepBackpressure(long waitMs) {
                sleptMs.addAndGet(waitMs);
            }

            @Override
            long currentTimeMillis() {
                return 500_000L;
            }
        };

        Message retriedMsg = message("m-retry-1", "u-fail");
        retriedMsg.setGatewayRecvAtMs(1000L);
        retriedMsg.setAttributes(new HashMap<>(Map.of(
                "_cheeseim_delivery_retry_count", "1",
                "customKey", "customVal")));

        // 同步重投失败必须向上抛异常交由 Kafka 回滚重试，禁止先提交 offset 静默丢消息。
        assertThrows(IllegalStateException.class, () -> listener.onBatch(List.of(retriedMsg)));
        // 原消息不得被重投元数据原地污染（避免单次投递内双计 retry_count 或污染共享对象）。
        Assertions.assertEquals("1", retriedMsg.getAttributes().get("_cheeseim_delivery_retry_count"));
        Assertions.assertFalse(retriedMsg.getAttributes().containsKey("_cheeseim_delivery_first_retry_ms"));
        // 投递给客户端的载荷不得泄露内部重试计数属性。
        var dispatchedAttrs = reqCaptor.getValue().getPayload().getMsg().getAttributes();
        Assertions.assertFalse(dispatchedAttrs.containsKey("_cheeseim_delivery_retry_count"));
        Assertions.assertEquals("customVal", dispatchedAttrs.get("customKey"));
        Assertions.assertEquals(1000L, reqCaptor.getValue().getPayload().getMsg().getGatewayRecvAtMs());
        // 定向重投前退避 100ms（第 2 次）+ 仅一次背压原地等待 200ms + 第 2 轮定向重投退避 100ms。
        Assertions.assertEquals(400L, sleptMs.get());
        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<byte[]> payloadCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(queueAdapter, Mockito.times(2)).send(any(), keyCaptor.capture(), payloadCaptor.capture());
        String expectedKey = com.cheeseocean.im.common.core.util.ConversationIdUtil.buildQueueKey(
                ChatType.PRIVATE, "u1", "u-fail", null);
        for (int i = 0; i < payloadCaptor.getAllValues().size(); i++) {
            Assertions.assertEquals(expectedKey, keyCaptor.getAllValues().get(i));
            Message requeued = QueueMessageMapper.parse(payloadCaptor.getAllValues().get(i));
            Assertions.assertEquals(1000L, requeued.getGatewayRecvAtMs());
            Assertions.assertEquals("2", requeued.getAttributes().get("_cheeseim_delivery_retry_count"));
            Assertions.assertEquals("500000", requeued.getAttributes().get("_cheeseim_delivery_first_retry_ms"));
        }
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

        DeliveryEventListener listener = new DeliveryEventListener(
                routeQuery,
                provider(routeReader),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(directPush),
                new OfflinePushEventFactory(),
                null);

        listener.onBatch(List.of(message("m1", "u2"), message("m2", "u-off")));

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
