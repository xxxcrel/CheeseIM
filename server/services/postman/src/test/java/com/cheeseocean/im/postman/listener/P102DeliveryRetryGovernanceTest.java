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
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.gateway.AsyncGatewayPushTransport;
import com.cheeseocean.im.common.core.gateway.GatewayPushFailureReason;
import com.cheeseocean.im.common.core.gateway.GatewayPushResult;
import com.cheeseocean.im.common.core.gateway.GatewayPushTransport;
import com.cheeseocean.im.common.core.push.OfflinePushEventFactory;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import com.cheeseocean.im.common.core.util.ConversationIdUtil;
import com.cheeseocean.im.postman.sender.OfflinePushEventProducer;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P1-02 投递重试治理测试：
 * 1. 基于类型化 {@link GatewayPushFailureReason} 决策重试次数与退避，不依赖错误明细字符串后缀；
 * 2. 累计重投时限超限时提前转离线兜底；
 * 3. seq 10 首次超时、seq 11 成功、seq 10 定向重投后送达，保留消息身份与分区键且不泄露内部属性；
 * 4. 多端部分节点成功时记录局部缺口指标且不重复触发离线提醒。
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
    void typedFailureReasonDrivesAttemptBudgetAndBackoffWithoutStringSuffixMatching() throws Exception {
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        AsyncGatewayPushTransport transport = mock(AsyncGatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);

        when(routeReader.findByUsers(any())).thenReturn(Map.of(
                "u-cb", List.of(route("u-cb", "c1", "gw-cb")),
                "u-timeout", List.of(route("u-timeout", "c2", "gw-slow"))));
        when(transport.isAvailable()).thenReturn(true);
        // 故意传入不含 ":circuit_open" / ":timeout" 后缀的不透明明细，验证完全依赖类型化枚举而非字符串解析。
        when(transport.pushDeliveryAsync(eq("gw-cb"), any())).thenReturn(CompletableFuture.completedFuture(
                GatewayPushResult.fallback(GatewayPushFailureReason.CIRCUIT_OPEN, "opaque-cb-detail")));
        when(transport.pushDeliveryAsync(eq("gw-slow"), any())).thenReturn(CompletableFuture.completedFuture(
                GatewayPushResult.fallback(GatewayPushFailureReason.TIMEOUT, "opaque-timeout-detail")));

        AtomicLong sleptMs = new AtomicLong();
        AtomicLong nowMs = new AtomicLong(100_000L);
        DeliveryEventListener listener = new DeliveryEventListener(
                mock(OnlineRouteQueryService.class),
                provider(routeReader),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(transport),
                new OfflinePushEventFactory(),
                provider(queueAdapter)) {
            @Override
            void sleepBackpressure(long waitMs) {
                sleptMs.addAndGet(waitMs);
            }

            @Override
            long currentTimeMillis() {
                return nowMs.get();
            }
        };

        // u-cb 已重试 1 次，CIRCUIT_OPEN 上限为 1 -> 立即转离线兜底；
        // u-timeout 已重试 1 次，TIMEOUT 上限为 3 -> 退避 100ms 后定向重投第 2 次。
        Message cbMsg = message("m-cb", "u-cb", 1L);
        cbMsg.setAttributes(new HashMap<>(Map.of("_cheeseim_delivery_retry_count", "1")));
        Message timeoutMsg = message("m-timeout", "u-timeout", 2L);
        timeoutMsg.setAttributes(new HashMap<>(Map.of("_cheeseim_delivery_retry_count", "1")));

        listener.onBatch(List.of(cbMsg, timeoutMsg));

        verify(offlineProducer).publish(eq("u-cb"), any());
        ArgumentCaptor<byte[]> requeueCaptor = ArgumentCaptor.forClass(byte[].class);
        String expectedKey = ConversationIdUtil.buildQueueKey(ChatType.PRIVATE, "u1", "u-timeout", null);
        verify(queueAdapter).send(eq(TopicNames.DELIVERY), eq(expectedKey), requeueCaptor.capture());

        assertEquals(100L, sleptMs.get(), "第 2 次定向重投应执行 100ms 有界退避");
        Message requeued = QueueMessageMapper.parse(requeueCaptor.getValue());
        assertEquals("m-timeout", requeued.getServerMsgId());
        assertEquals("2", requeued.getAttributes().get("_cheeseim_delivery_retry_count"));
        assertEquals("100000", requeued.getAttributes().get("_cheeseim_delivery_first_retry_ms"));
        assertEquals(1.0, registry.get("cheeseim.delivery.retry")
                .tags("reason", "circuit_open", "action", "offline_fallback").counter().count());
        assertEquals(1.0, registry.get("cheeseim.delivery.retry")
                .tags("reason", "timeout", "action", "targeted_requeue").counter().count());
    }

    @Test
    void cumulativeRetryElapsedDeadlineShouldFallbackToOfflinePushEvenBeforeMaxAttempts() {
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        AsyncGatewayPushTransport transport = mock(AsyncGatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);

        when(routeReader.findByUser("u2")).thenReturn(List.of(route("u2", "c1", "gw-slow")));
        when(transport.isAvailable()).thenReturn(true);
        when(transport.pushDeliveryAsync(eq("gw-slow"), any())).thenReturn(CompletableFuture.completedFuture(
                GatewayPushResult.fallback(GatewayPushFailureReason.TIMEOUT)));

        DeliveryEventListener listener = new DeliveryEventListener(
                mock(OnlineRouteQueryService.class),
                provider(routeReader),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(transport),
                new OfflinePushEventFactory(),
                provider(queueAdapter)) {
            @Override
            long currentTimeMillis() {
                return 200_000L;
            }
        };

        // 仅重试 1 次（< 3），但距离首次重试已过去 12s（> 10s 累计时限），必须停止重投并转离线兜底。
        Message expiredRetryMsg = message("m-expired", "u2", 5L);
        expiredRetryMsg.setAttributes(new HashMap<>(Map.of(
                "_cheeseim_delivery_retry_count", "1",
                "_cheeseim_delivery_first_retry_ms", "188000")));

        listener.onBatch(List.of(expiredRetryMsg));

        verify(queueAdapter, never()).send(any(), any(), any());
        verify(offlineProducer).publish(eq("u2"), any());
    }

    @Test
    void seq10FailsFirstSeq11SucceedsThenSeq10RedeliversWithoutDuplicateOrAttributeLeak() throws Exception {
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        AsyncGatewayPushTransport transport = mock(AsyncGatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);

        when(routeReader.findByUser("u2")).thenReturn(List.of(route("u2", "c1", "gw-1")));
        when(routeReader.findByUsers(any())).thenReturn(Map.of("u2", List.of(route("u2", "c1", "gw-1"))));
        when(transport.isAvailable()).thenReturn(true);

        List<Message> deliveredToGateway = new ArrayList<>();
        when(transport.pushDeliveryAsync(eq("gw-1"), any())).thenAnswer(inv -> {
            DispatchMessageReq req = inv.getArgument(1);
            Message dispatched = req.getPayload().getMsg();
            if (Long.valueOf(10L).equals(dispatched.getSeq()) && deliveredToGateway.isEmpty()) {
                return CompletableFuture.completedFuture(
                        GatewayPushResult.fallback(GatewayPushFailureReason.TIMEOUT));
            }
            deliveredToGateway.add(dispatched);
            return CompletableFuture.completedFuture(GatewayPushResult.delivered());
        });

        AtomicLong sleptMs = new AtomicLong();
        DeliveryEventListener listener = new DeliveryEventListener(
                mock(OnlineRouteQueryService.class),
                provider(routeReader),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(transport),
                new OfflinePushEventFactory(),
                provider(queueAdapter)) {
            @Override
            void sleepBackpressure(long waitMs) {
                sleptMs.addAndGet(waitMs);
            }
        };

        Message seq10 = message("srv-10", "u2", 10L);
        Message seq11 = message("srv-11", "u2", 11L);
        listener.onBatch(List.of(seq10, seq11));

        // 第 1 批：seq 11 已成功送达，仅 seq 10 被定向重投（不重放 seq 11）。
        assertEquals(1, deliveredToGateway.size());
        assertEquals(11L, deliveredToGateway.get(0).getSeq());
        assertEquals(50L, sleptMs.get());

        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<byte[]> payloadCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(queueAdapter).send(eq(TopicNames.DELIVERY), keyCaptor.capture(), payloadCaptor.capture());
        assertEquals(ConversationIdUtil.buildQueueKey(ChatType.PRIVATE, "u1", "u2", null),
                keyCaptor.getValue(), "定向重投必须沿用业务分区键");

        Message requeuedSeq10 = QueueMessageMapper.parse(payloadCaptor.getValue());
        assertEquals("srv-10", requeuedSeq10.getServerMsgId());
        assertEquals(10L, requeuedSeq10.getSeq());

        // 第 2 批：重投的 seq 10 消费成功，且下发到网关的载荷不得泄露内部重试属性。
        listener.onBatch(List.of(requeuedSeq10));
        assertEquals(2, deliveredToGateway.size());
        assertEquals(10L, deliveredToGateway.get(1).getSeq());
        assertEquals("srv-10", deliveredToGateway.get(1).getServerMsgId());
        Map<String, String> attrs = deliveredToGateway.get(1).getAttributes();
        assertTrue(attrs == null || (!attrs.containsKey("_cheeseim_delivery_retry_count")
                && !attrs.containsKey("_cheeseim_delivery_first_retry_ms")));
        verify(offlineProducer, never()).publish(any(), any());
    }

    @Test
    void multiDevicePartialNodeDeliveryRecordsGapMetricWithoutOfflineAlertOrFullRetry() {
        OnlineRouteQueryService routeQuery = mock(OnlineRouteQueryService.class);
        AsyncGatewayPushTransport transport = mock(AsyncGatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);

        when(routeQuery.findByUser("u2")).thenReturn(List.of(
                route("u2", "conn-slow", "gw-slow"),
                route("u2", "conn-ok", "gw-ok")));
        when(transport.isAvailable()).thenReturn(true);
        when(transport.pushDeliveryAsync(eq("gw-slow"), any())).thenReturn(CompletableFuture.completedFuture(
                GatewayPushResult.fallback(GatewayPushFailureReason.TIMEOUT)));
        when(transport.pushDeliveryAsync(eq("gw-ok"), any())).thenReturn(CompletableFuture.completedFuture(
                GatewayPushResult.delivered()));

        DeliveryEventListener listener = new DeliveryEventListener(
                routeQuery,
                provider(null),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(transport),
                new OfflinePushEventFactory(),
                provider(queueAdapter));

        listener.handle(message("srv-multi", "u2", 20L));

        verify(offlineProducer, never()).publish(any(), any());
        verify(queueAdapter, never()).send(any(), any(), any());
        assertEquals(1.0, registry.get("cheeseim.delivery.retry")
                .tags("reason", "timeout", "action", "partial_node_gap").counter().count());
    }

    @Test
    void decideRequeueActionCoversExactAttemptAndElapsedBoundaries() {
        long firstMs = 100_000L;
        // 节点不可达（断路器/通道不可用）：上限 1 次，0 可重投、1 恰好到限转离线资格判定。
        assertEquals(DeliveryEventListener.RequeueDecision.TARGETED_REQUEUE,
                DeliveryEventListener.decideRequeueAction(GatewayPushFailureReason.CHANNEL_UNAVAILABLE, 0, firstMs, firstMs + 500L));
        assertEquals(DeliveryEventListener.RequeueDecision.OFFLINE_FALLBACK,
                DeliveryEventListener.decideRequeueAction(GatewayPushFailureReason.CHANNEL_UNAVAILABLE, 1, firstMs, firstMs + 500L));
        assertEquals(DeliveryEventListener.RequeueDecision.OFFLINE_FALLBACK,
                DeliveryEventListener.decideRequeueAction(GatewayPushFailureReason.CIRCUIT_OPEN, 1, firstMs, firstMs));

        // 瞬态超时（默认上限 3 次）：2 可重投、3 恰好到限、4 超限。
        assertEquals(DeliveryEventListener.RequeueDecision.TARGETED_REQUEUE,
                DeliveryEventListener.decideRequeueAction(GatewayPushFailureReason.TIMEOUT, 2, firstMs, firstMs + 9_999L));
        assertEquals(DeliveryEventListener.RequeueDecision.OFFLINE_FALLBACK,
                DeliveryEventListener.decideRequeueAction(GatewayPushFailureReason.TIMEOUT, 3, firstMs, firstMs + 100L));
        assertEquals(DeliveryEventListener.RequeueDecision.OFFLINE_FALLBACK,
                DeliveryEventListener.decideRequeueAction(GatewayPushFailureReason.TIMEOUT, 4, firstMs, firstMs + 100L));

        // 累计时限 10_000ms 边界：9_999ms 仍可重投，10_000ms 恰好到限与 10_001ms 超限均转离线资格判定。
        assertEquals(DeliveryEventListener.RequeueDecision.TARGETED_REQUEUE,
                DeliveryEventListener.decideRequeueAction(GatewayPushFailureReason.TIMEOUT, 1, firstMs, firstMs + 9_999L));
        assertEquals(DeliveryEventListener.RequeueDecision.OFFLINE_FALLBACK,
                DeliveryEventListener.decideRequeueAction(GatewayPushFailureReason.TIMEOUT, 1, firstMs, firstMs + 10_000L));
        assertEquals(DeliveryEventListener.RequeueDecision.OFFLINE_FALLBACK,
                DeliveryEventListener.decideRequeueAction(GatewayPushFailureReason.TIMEOUT, 1, firstMs, firstMs + 10_001L));
    }

    @Test
    void nonBackpressurePublishFailureSkipsInPlaceWaitAndReplaysFullBatch() {
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        AsyncGatewayPushTransport transport = mock(AsyncGatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);

        when(routeReader.findByUsers(any())).thenReturn(Map.of("u2", List.of(route("u2", "c1", "gw-1"))));
        when(transport.isAvailable()).thenReturn(true);
        when(transport.pushDeliveryAsync(eq("gw-1"), any())).thenReturn(CompletableFuture.completedFuture(
                GatewayPushResult.fallback(GatewayPushFailureReason.TRANSPORT_ERROR, "io-reset")));
        org.mockito.Mockito.doThrow(new IllegalStateException("broker down"))
                .when(queueAdapter).send(any(), any(), any());

        AtomicLong sleptMs = new AtomicLong();
        DeliveryEventListener listener = new DeliveryEventListener(
                mock(OnlineRouteQueryService.class),
                provider(routeReader),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(transport),
                new OfflinePushEventFactory(),
                provider(queueAdapter)) {
            @Override
            void sleepBackpressure(long waitMs) {
                sleptMs.addAndGet(waitMs);
            }

            @Override
            long currentTimeMillis() {
                return 125_000L;
            }
        };

        Message msg = message("m-io", "u2", 30L);
        msg.setAttributes(new HashMap<>(Map.of(
                "_cheeseim_delivery_retry_count", "0",
                "_cheeseim_delivery_first_retry_ms", "123456")));

        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalStateException.class, () -> listener.onBatch(List.of(msg)));
        // 非背压故障不执行原地背压重试（仅在尝试定向重投前退避 50ms，失败后直接整批重放）。
        assertEquals(50L, sleptMs.get());
        verify(queueAdapter, org.mockito.Mockito.times(1)).send(eq(TopicNames.DELIVERY), any(), any());
        assertEquals(1.0, registry.get("cheeseim.delivery.retry")
                .tags("reason", "transport_error", "action", "full_batch_replay").counter().count());
        assertEquals("0", msg.getAttributes().get("_cheeseim_delivery_retry_count"));
        assertEquals("123456", msg.getAttributes().get("_cheeseim_delivery_first_retry_ms"));
    }

    @Test
    void exhaustedBudgetRespectsNeedOfflinePushOptionAndDoesNotForceOffline() {
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        AsyncGatewayPushTransport transport = mock(AsyncGatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);

        when(routeReader.findByUsers(any())).thenReturn(Map.of("u2", List.of(route("u2", "c1", "gw-1"))));
        when(transport.isAvailable()).thenReturn(true);
        when(transport.pushDeliveryAsync(eq("gw-1"), any())).thenReturn(CompletableFuture.completedFuture(
                GatewayPushResult.fallback(GatewayPushFailureReason.TIMEOUT)));

        DeliveryEventListener listener = new DeliveryEventListener(
                mock(OnlineRouteQueryService.class),
                provider(routeReader),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(transport),
                new OfflinePushEventFactory(),
                provider(queueAdapter));

        Message msg = message("m-no-offline", "u2", 31L);
        msg.getOptions().setNeedOfflinePush(false);
        msg.setAttributes(new HashMap<>(Map.of("_cheeseim_delivery_retry_count", "3")));

        listener.onBatch(List.of(msg));

        verify(queueAdapter, never()).send(any(), any(), any());
        verify(offlineProducer, never()).publish(any(), any());
        assertEquals(1.0, registry.get("cheeseim.delivery.retry")
                .tags("reason", "timeout", "action", "offline_fallback").counter().count());
    }

    @Test
    void groupTargetedRequeuePreservesPartitionKeyAndDoesNotMutateOriginalMessage() throws Exception {
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        AsyncGatewayPushTransport transport = mock(AsyncGatewayPushTransport.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);

        when(routeReader.findByUser("m-u2")).thenReturn(List.of(route("m-u2", "c1", "gw-1")));
        when(transport.isAvailable()).thenReturn(true);
        when(transport.pushDeliveryAsync(eq("gw-1"), any())).thenReturn(CompletableFuture.completedFuture(
                GatewayPushResult.fallback(GatewayPushFailureReason.TIMEOUT)));

        DeliveryEventListener listener = new DeliveryEventListener(
                mock(OnlineRouteQueryService.class),
                provider(routeReader),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(transport),
                new OfflinePushEventFactory(),
                provider(queueAdapter)) {
            @Override
            void sleepBackpressure(long waitMs) {
            }

            @Override
            long currentTimeMillis() {
                return 300_000L;
            }
        };

        Message groupMsg = message("srv-g1", "m-u2", 40L);
        groupMsg.setChatType(ChatType.GROUP);
        groupMsg.setGroupId("grp-9");
        groupMsg.setAttributes(new HashMap<>(Map.of("origin", "shared")));

        listener.onBatch(List.of(groupMsg));

        ArgumentCaptor<byte[]> payloadCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(queueAdapter).send(eq(TopicNames.DELIVERY), eq("g:grp-9:m-u2"), payloadCaptor.capture());
        // 原消息对象不得被写入内部重试属性。
        assertFalse(groupMsg.getAttributes().containsKey("_cheeseim_delivery_retry_count"));
        assertFalse(groupMsg.getAttributes().containsKey("_cheeseim_delivery_first_retry_ms"));
        assertEquals("shared", groupMsg.getAttributes().get("origin"));

        Message requeued = QueueMessageMapper.parse(payloadCaptor.getValue());
        assertEquals("1", requeued.getAttributes().get("_cheeseim_delivery_retry_count"));
        assertEquals("300000", requeued.getAttributes().get("_cheeseim_delivery_first_retry_ms"));
        assertEquals("shared", requeued.getAttributes().get("origin"));
    }

    private static RouteSnapshot route(String userId, String connId, String nodeId) {
        RouteSnapshot route = new RouteSnapshot();
        route.setUserId(userId);
        route.setConnectionId(connId);
        route.setGatewayNode(nodeId);
        return route;
    }

    private static Message message(String id, String receiverId, long seq) {
        Message message = new Message();
        message.setServerMsgId(id);
        message.setSenderId("u1");
        message.setReceiverId(receiverId);
        message.setChatType(ChatType.PRIVATE);
        message.setContentType(ContentType.TEXT);
        message.setSeq(seq);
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
