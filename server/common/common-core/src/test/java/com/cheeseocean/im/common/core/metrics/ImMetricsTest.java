package com.cheeseocean.im.common.core.metrics;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SendMessageReq;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionResult;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionService;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.send.IngressMessagePublisher;
import com.cheeseocean.im.common.core.send.MessageSendPipeline;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class ImMetricsTest {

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
    void shouldRecordBoundedCountersTimersAndGauge() {
        long started = ImMetrics.startTimer();
        ImMetrics.queuePublish("kafka", "ingress", true, started);
        ImMetrics.nodeQueueDepth("node-a", "ready", 7);
        ImMetrics.typing("suppressed");

        assertEquals(1, registry.get("cheeseim.queue.publish")
                .tags("backend", "kafka", "topic", "ingress", "result", "success").counter().count());
        assertNotNull(registry.get("cheeseim.queue.publish.latency").timer());
        assertEquals(7, registry.get("cheeseim.node.queue.depth")
                .tags("node", "node-a", "state", "ready").gauge().value());
        assertEquals(1, registry.get("cheeseim.typing.signal").tag("result", "suppressed").counter().count());
    }

    @Test
    void shouldRecordOfflinePushVendorAndPreVendorOutcomesWithLowCardinalityTags() {
        long started = ImMetrics.startTimer();
        ImMetrics.offlinePush("FCM", "success", started);
        ImMetrics.offlinePush("APNs", "retryable", started);
        ImMetrics.offlinePushOutcome("none", "suppressed");

        assertEquals(1, registry.get("cheeseim.offline.push")
                .tags("provider", "FCM", "result", "success").counter().count());
        assertNotNull(registry.get("cheeseim.offline.push.latency")
                .tags("provider", "FCM", "result", "success").timer());
        assertEquals(1, registry.get("cheeseim.offline.push")
                .tags("provider", "APNs", "result", "retryable").counter().count());
        assertEquals(1, registry.get("cheeseim.offline.push")
                .tags("provider", "none", "result", "suppressed").counter().count());
    }

    @Test
    void shouldMeasureEachSendAttemptAndBrokerAckedAcceptance() {
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        MessageSendPermissionService permission = mock(MessageSendPermissionService.class);
        when(permission.check(any())).thenReturn(new MessageSendPermissionResult());
        when(publisher.publishAsync(any())).thenReturn(CompletableFuture.completedFuture(null));
        MessageSendPipeline pipeline = MessageSendPipeline.forDurableRecovery(
                publisher, historyRepo, () -> permission, null, null, null);

        SendMessageReq firstReq = request();
        pipeline.sendMessage(firstReq);
        pipeline.sendMessageAsync(request(), Runnable::run).join();

        MessageIdMapping persisted = new MessageIdMapping();
        persisted.setConversationId(firstReq.getMsg().getConversationId());
        persisted.setSenderId("sender");
        persisted.setClientMsgId("client");
        persisted.setServerMsgId(firstReq.getMsg().getServerMsgId());
        persisted.setSendTime(2000L);
        persisted.setPayloadFingerprint(firstReq.getMsg().getPayloadFingerprint());
        when(historyRepo.findMappingByClientMessageId(anyString(), anyString(), anyString()))
                .thenReturn(persisted);
        pipeline.sendMessageAsync(request(), Runnable::run).join();
        pipeline.sendMessage(null);

        assertEquals(3, registry.get("cheeseim.chat.send").tag("result", "accepted").counter().count());
        assertEquals(2, registry.get("cheeseim.chat.send.first.accepted").counter().count());
        assertEquals(1, registry.get("cheeseim.chat.send").tag("result", "invalid_param").counter().count());
        assertEquals(4, registry.get("cheeseim.message.stage.latency").tag("stage", "gateway_ingress").timer().count());
    }

    @Test
    void shouldMeasurePublishFailureTimeoutAndExecutorRejectionOnce() {
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);
        MessageSendPermissionService permission = mock(MessageSendPermissionService.class);
        when(permission.check(any())).thenReturn(new MessageSendPermissionResult());
        MessageSendPipeline pipeline = MessageSendPipeline.forGateway(
                publisher, () -> permission, null, null, null);
        doThrow(new IllegalStateException("queue failure")).when(publisher).publish(any());
        assertThrows(IllegalStateException.class, () -> pipeline.sendMessage(request()));

        when(publisher.publishAsync(any())).thenReturn(CompletableFuture.failedFuture(new TimeoutException()));
        assertThrows(CompletionException.class, () -> pipeline.sendMessageAsync(request(), Runnable::run).join());

        CompletableFuture<Void> brokerAck = new CompletableFuture<>();
        when(publisher.publishAsync(any())).thenReturn(brokerAck);
        var rejected = pipeline.sendMessageAsync(request(), command -> { throw new RejectedExecutionException(); });
        brokerAck.complete(null);
        assertThrows(CompletionException.class, rejected::join);
        assertThrows(CompletionException.class, () -> pipeline.sendMessageAsync(request(),
                command -> { throw new RejectedExecutionException(); }, Runnable::run).join());

        assertEquals(1, registry.get("cheeseim.chat.send").tag("result", "queue_failed").counter().count());
        assertEquals(1, registry.get("cheeseim.chat.send").tag("result", "timeout").counter().count());
        assertEquals(2, registry.get("cheeseim.chat.send").tag("result", "rejected").counter().count());
        assertEquals(4, registry.get("cheeseim.message.stage.latency").tag("stage", "gateway_ingress").timer().count());
    }

    @Test
    void shouldRegisterOnlineDeliveryAndCleanupQueueGaugesAndRecordCleanupBatchMetrics() {
        ImMetrics.registerOnlineDeliveryQueueGauges(() -> 42, () -> 65_536);
        ImMetrics.registerCleanupQueueGauges(() -> 15, () -> 120_000);

        long started = ImMetrics.startTimer();
        ImMetrics.cleanupBatch("route", 500, started);
        ImMetrics.cleanupBatch("lease", -3, started);
        ImMetrics.cleanupBatch("   ", 2, started);

        assertEquals(42D, registry.get("cheeseim.postmaster.online.delivery.queue.depth").gauge().value());
        assertEquals(65_536D, registry.get("cheeseim.postmaster.online.delivery.queue.capacity").gauge().value());
        assertEquals(15D, registry.get("cheeseim.postoffice.cleanup.queue.depth").gauge().value());
        assertEquals(120_000D, registry.get("cheeseim.postoffice.cleanup.queue.capacity").gauge().value());

        assertEquals(1D, registry.get("cheeseim.postoffice.cleanup.batch").tag("kind", "route").counter().count());
        assertEquals(500D, registry.get("cheeseim.postoffice.cleanup.items").tag("kind", "route").counter().count());
        assertEquals(1L, registry.get("cheeseim.postoffice.cleanup.batch.latency").tag("kind", "route").timer().count());

        assertEquals(1D, registry.get("cheeseim.postoffice.cleanup.batch").tag("kind", "lease").counter().count());
        assertEquals(0D, registry.get("cheeseim.postoffice.cleanup.items").tag("kind", "lease").counter().count());
        assertEquals(1L, registry.get("cheeseim.postoffice.cleanup.batch.latency").tag("kind", "lease").timer().count());

        assertEquals(1D, registry.get("cheeseim.postoffice.cleanup.batch").tag("kind", "unknown").counter().count());
        assertEquals(2D, registry.get("cheeseim.postoffice.cleanup.items").tag("kind", "unknown").counter().count());
    }

    @Test
    void shouldRegisterSendPrepareQueueGaugesAndRecordWaitTimerAndOverloadEvents() {
        ImMetrics.registerSendPrepareQueueGauges(() -> 12, () -> 8_000);
        ImMetrics.sendPrepareQueueWait(TimeUnit.MILLISECONDS.toNanos(25));
        ImMetrics.gatewayEvent("send_prepare_queue_full");
        ImMetrics.gatewayEvent("send_prepare_queue_timeout");

        assertEquals(12D, registry.get("cheeseim.gateway.send.prepare.queue").tag("stat", "queued").gauge().value());
        assertEquals(8_000D, registry.get("cheeseim.gateway.send.prepare.queue").tag("stat", "capacity").gauge().value());
        assertEquals(1L, registry.get("cheeseim.gateway.send.prepare.wait").timer().count());
        assertEquals(25D, registry.get("cheeseim.gateway.send.prepare.wait").timer().totalTime(TimeUnit.MILLISECONDS), 0.1D);
        assertEquals(1D, registry.get("cheeseim.gateway.event").tag("event", "send_prepare_queue_full").counter().count());
        assertEquals(1D, registry.get("cheeseim.gateway.event").tag("event", "send_prepare_queue_timeout").counter().count());
    }

    @Test
    void shouldRegisterStatusBatcherGaugesAndRecordStatusBatchMetrics() {
        ImMetrics.registerStatusBatcherGauges("delivery", () -> 18, () -> 4_096, () -> 3);
        ImMetrics.registerStatusBatcherGauges("read", () -> 7, () -> 2_048, () -> 1);

        long started = ImMetrics.startTimer();
        ImMetrics.statusBatch("delivery", 64, started);
        ImMetrics.statusBatch("read", -5, started);
        ImMetrics.statusBatch("   ", 9, started);

        assertEquals(18D, registry.get("cheeseim.gateway.status.batcher.queue")
                .tags("kind", "delivery", "stat", "queued").gauge().value());
        assertEquals(4_096D, registry.get("cheeseim.gateway.status.batcher.queue")
                .tags("kind", "delivery", "stat", "capacity").gauge().value());
        assertEquals(3D, registry.get("cheeseim.gateway.status.batcher.inflight")
                .tag("kind", "delivery").gauge().value());

        assertEquals(7D, registry.get("cheeseim.gateway.status.batcher.queue")
                .tags("kind", "read", "stat", "queued").gauge().value());
        assertEquals(2_048D, registry.get("cheeseim.gateway.status.batcher.queue")
                .tags("kind", "read", "stat", "capacity").gauge().value());
        assertEquals(1D, registry.get("cheeseim.gateway.status.batcher.inflight")
                .tag("kind", "read").gauge().value());

        assertEquals(1D, registry.get("cheeseim.gateway.status.batch").tag("kind", "delivery").counter().count());
        assertEquals(64D, registry.get("cheeseim.gateway.status.batch.items").tag("kind", "delivery").counter().count());
        assertEquals(1L, registry.get("cheeseim.gateway.status.batch.latency").tag("kind", "delivery").timer().count());

        assertEquals(1D, registry.get("cheeseim.gateway.status.batch").tag("kind", "read").counter().count());
        assertEquals(0D, registry.get("cheeseim.gateway.status.batch.items").tag("kind", "read").counter().count());
        assertEquals(1L, registry.get("cheeseim.gateway.status.batch.latency").tag("kind", "read").timer().count());

        assertEquals(1D, registry.get("cheeseim.gateway.status.batch").tag("kind", "unknown").counter().count());
        assertEquals(9D, registry.get("cheeseim.gateway.status.batch.items").tag("kind", "unknown").counter().count());
    }

    @Test
    void shouldRegisterPermissionBatcherGaugesAndRecordPermissionBatchMetrics() {
        ImMetrics.registerPermissionBatcherGauges(() -> 24, () -> 8_192, () -> 4);

        long started = ImMetrics.startTimer();
        ImMetrics.permissionBatch(32, started);
        ImMetrics.permissionBatch(-7, started);

        assertEquals(24D, registry.get("cheeseim.gateway.permission.batcher.queue")
                .tag("stat", "queued").gauge().value());
        assertEquals(8_192D, registry.get("cheeseim.gateway.permission.batcher.queue")
                .tag("stat", "capacity").gauge().value());
        assertEquals(4D, registry.get("cheeseim.gateway.permission.batcher.inflight").gauge().value());

        assertEquals(2D, registry.get("cheeseim.gateway.permission.batch").counter().count());
        assertEquals(32D, registry.get("cheeseim.gateway.permission.batch.items").counter().count());
        assertEquals(2L, registry.get("cheeseim.gateway.permission.batch.latency").timer().count());
    }

    private static SendMessageReq request() {
        Message message = new Message();
        message.setSenderId("sender");
        message.setReceiverId("receiver");
        message.setClientMsgId("client");
        message.setChatType(ChatType.PRIVATE);
        message.setContentType(ContentType.TEXT);
        return new SendMessageReq(message);
    }
}
