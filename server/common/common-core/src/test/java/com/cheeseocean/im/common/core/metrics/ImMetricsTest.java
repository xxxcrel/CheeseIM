package com.cheeseocean.im.common.core.metrics;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SendMessageReq;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionResult;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionService;
import com.cheeseocean.im.common.core.send.IngressMessagePublisher;
import com.cheeseocean.im.common.core.send.MessageSendPipeline;
import com.cheeseocean.im.common.core.store.idempotency.message.MessageSendInboxStore;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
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
    void shouldMeasureEachSendAttemptAndOnlyFirstAcceptance() {
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);
        MessageSendInboxStore store = mock(MessageSendInboxStore.class);
        MessageSendPermissionService permission = mock(MessageSendPermissionService.class);
        when(permission.check(any())).thenReturn(new MessageSendPermissionResult());
        when(store.claim(anyString(), anyString(), anyString(), anyString(), anyLong()))
                .thenReturn(new MessageSendInboxStore.Claim(
                        MessageSendInboxStore.ClaimStatus.ACQUIRED, "srv", 1000L, 0L, true));
        when(store.markAccepted(anyString(), anyString(), anyString(), anyLong()))
                .thenReturn(new MessageSendInboxStore.Acceptance(2000L, true))
                .thenReturn(new MessageSendInboxStore.Acceptance(2000L, false));
        when(publisher.publishAsync(any())).thenReturn(CompletableFuture.completedFuture(null));
        MessageSendPipeline pipeline = MessageSendPipeline.forGateway(publisher, store, () -> permission, null, null, null);

        pipeline.sendMessage(request());
        pipeline.sendMessageAsync(request(), Runnable::run).join();
        when(store.claim(anyString(), anyString(), anyString(), anyString(), anyLong()))
                .thenReturn(new MessageSendInboxStore.Claim(
                        MessageSendInboxStore.ClaimStatus.ACCEPTED, "srv", 1000L, 2000L, true));
        pipeline.sendMessageAsync(request(), Runnable::run).join();
        pipeline.sendMessage(null);

        assertEquals(3, registry.get("cheeseim.chat.send").tag("result", "accepted").counter().count());
        assertEquals(1, registry.get("cheeseim.chat.send.first.accepted").counter().count());
        assertEquals(1, registry.get("cheeseim.chat.send").tag("result", "invalid_param").counter().count());
        assertEquals(4, registry.get("cheeseim.message.stage.latency").tag("stage", "gateway_ingress").timer().count());
    }

    @Test
    void shouldMeasurePublishFailureTimeoutAndExecutorRejectionOnce() {
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);
        MessageSendInboxStore store = mock(MessageSendInboxStore.class);
        when(store.claim(anyString(), anyString(), anyString(), anyString(), anyLong()))
                .thenReturn(new MessageSendInboxStore.Claim(
                        MessageSendInboxStore.ClaimStatus.ACQUIRED, "srv", 1000L, 0L, true));
        MessageSendPipeline pipeline = MessageSendPipeline.forGateway(publisher, store, null, null, null, null);
        doThrow(new IllegalStateException("queue failure")).when(publisher).publish(any());
        assertThrows(IllegalStateException.class, () -> pipeline.sendMessage(request()));
        verify(store).release(anyString(), anyString());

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
