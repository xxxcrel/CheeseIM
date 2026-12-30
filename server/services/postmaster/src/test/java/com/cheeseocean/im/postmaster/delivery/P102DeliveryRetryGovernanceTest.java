package com.cheeseocean.im.postmaster.delivery;

import com.cheeseocean.im.common.api.dispatch.OnlineDispatcher;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.OfflinePushTriggerReason;
import com.cheeseocean.im.common.api.event.OfflinePushEvent;
import com.cheeseocean.im.common.api.route.OnlineRouteQueryService;
import com.cheeseocean.im.common.core.gateway.AsyncGatewayPushTransport;
import com.cheeseocean.im.common.core.gateway.GatewayPushFailureReason;
import com.cheeseocean.im.common.core.gateway.GatewayPushResult;
import com.cheeseocean.im.common.core.push.OfflinePushEventFactory;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import com.cheeseocean.im.postmaster.sender.OfflinePushEventProducer;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 投递瞬态/熔断失败治理测试：
 * 1. 全节点瞬态或熔断失败不阻塞、不回灌队列，按 needOfflinePush 开关门控转离线推送并打点；
 * 2. 多端部分节点成功时记录局部缺口指标且不重复触发离线提醒。
 */
class P102DeliveryRetryGovernanceTest {

    private SimpleMeterRegistry registry;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        Metrics.addRegistry(registry);
    }

    @AfterEach
    void tearDown() {
        Metrics.removeRegistry(registry);
        registry.close();
    }

    @Test
    void transientAndCircuitOpenFailuresFallbackToOfflinePushInBatchAndRecordMetrics() {
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        AsyncGatewayPushTransport transport = mock(AsyncGatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);

        when(routeReader.findByUsers(any())).thenReturn(Map.of(
                "u-cb", List.of(route("u-cb", "c1", "gw-cb")),
                "u-timeout", List.of(route("u-timeout", "c2", "gw-slow"))));
        when(transport.isAvailable()).thenReturn(true);
        when(transport.pushDeliveryAsync(eq("gw-cb"), any())).thenReturn(CompletableFuture.completedFuture(
                GatewayPushResult.fallback(GatewayPushFailureReason.CIRCUIT_OPEN, "opaque-cb-detail")));
        when(transport.pushDeliveryAsync(eq("gw-slow"), any())).thenReturn(CompletableFuture.completedFuture(
                GatewayPushResult.fallback(GatewayPushFailureReason.TIMEOUT, "opaque-timeout-detail")));

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                mock(OnlineRouteQueryService.class),
                provider(routeReader),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(transport),
                new OfflinePushEventFactory());

        dispatcher.deliverBatch(List.of(message("m-cb", "u-cb", 1L, true), message("m-timeout", "u-timeout", 2L, true)));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<KeyedMessage<OfflinePushEvent>>> batchCaptor = ArgumentCaptor.forClass(List.class);
        verify(offlineProducer).publishBatch(batchCaptor.capture());
        assertEquals(2, batchCaptor.getValue().size());
        assertEquals(OfflinePushTriggerReason.NODE_DELIVERY_FAILED,
                batchCaptor.getValue().get(0).payload().getTriggerReason());
        assertEquals(OfflinePushTriggerReason.NODE_DELIVERY_FAILED,
                batchCaptor.getValue().get(1).payload().getTriggerReason());
        assertEquals(1.0, registry.get("cheeseim.delivery.retry")
                .tags("reason", "circuit_open", "action", "offline_fallback").counter().count());
        assertEquals(1.0, registry.get("cheeseim.delivery.retry")
                .tags("reason", "timeout", "action", "offline_fallback").counter().count());
    }

    @Test
    void retryableFailureRespectsNeedOfflinePushOptionAndDoesNotForceOffline() {
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        AsyncGatewayPushTransport transport = mock(AsyncGatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);

        when(routeReader.findByUsers(any())).thenReturn(Map.of("u2", List.of(route("u2", "c1", "gw-1"))));
        when(transport.isAvailable()).thenReturn(true);
        when(transport.pushDeliveryAsync(eq("gw-1"), any())).thenReturn(CompletableFuture.completedFuture(
                GatewayPushResult.fallback(GatewayPushFailureReason.TIMEOUT)));

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                mock(OnlineRouteQueryService.class),
                provider(routeReader),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(transport),
                new OfflinePushEventFactory());

        dispatcher.deliverBatch(List.of(message("m-no-offline", "u2", 31L, false)));

        verify(offlineProducer, never()).publish(any(), any());
        verify(offlineProducer, never()).publishBatch(any());
        assertEquals(1.0, registry.get("cheeseim.delivery.retry")
                .tags("reason", "timeout", "action", "offline_fallback").counter().count());
    }

    @Test
    void multiDevicePartialNodeDeliveryRecordsGapMetricWithoutOfflineAlertOrRetry() {
        OnlineRouteQueryService routeQuery = mock(OnlineRouteQueryService.class);
        AsyncGatewayPushTransport transport = mock(AsyncGatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);

        when(routeQuery.findByUser("u2")).thenReturn(List.of(
                route("u2", "conn-slow", "gw-slow"),
                route("u2", "conn-ok", "gw-ok")));
        when(transport.isAvailable()).thenReturn(true);
        when(transport.pushDeliveryAsync(eq("gw-slow"), any())).thenReturn(CompletableFuture.completedFuture(
                GatewayPushResult.fallback(GatewayPushFailureReason.TIMEOUT)));
        when(transport.pushDeliveryAsync(eq("gw-ok"), any())).thenReturn(CompletableFuture.completedFuture(
                GatewayPushResult.delivered()));

        OnlineDeliveryDispatcher dispatcher = new OnlineDeliveryDispatcher(
                routeQuery,
                provider(null),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(transport),
                new OfflinePushEventFactory());

        dispatcher.handle(message("srv-multi", "u2", 20L, true));

        verify(offlineProducer, never()).publish(any(), any());
        verify(offlineProducer, never()).publishBatch(any());
        assertEquals(1.0, registry.get("cheeseim.delivery.retry")
                .tags("reason", "timeout", "action", "partial_node_gap").counter().count());
    }

    private static RouteSnapshot route(String userId, String connId, String nodeId) {
        RouteSnapshot route = new RouteSnapshot();
        route.setUserId(userId);
        route.setConnectionId(connId);
        route.setGatewayNode(nodeId);
        return route;
    }

    private static Message message(String id, String receiverId, long seq, boolean needOfflinePush) {
        Message message = new Message();
        message.setServerMsgId(id);
        message.setSenderId("u1");
        message.setReceiverId(receiverId);
        message.setChatType(ChatType.PRIVATE);
        message.setContentType(ContentType.TEXT);
        message.setSeq(seq);
        MessageOptions options = new MessageOptions();
        options.setNeedOfflinePush(needOfflinePush);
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
