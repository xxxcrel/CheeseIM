package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SendMessageReq;
import com.cheeseocean.im.common.api.dto.message.SendMessageResp;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionResult;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionService;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.postoffice.config.PostOfficeProperties;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link GatewayMessageSender} 有界 {@code send-prepare} 队列过载保护与观测指标单元测试。
 *
 * @author xxxcrel
 */
class GatewayMessageSenderTest {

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
    void normalPathShouldRecordPrepareWaitTimerQueueGaugesAndReturnAcceptedAck() throws Exception {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        when(queueAdapter.sendAsync(anyString(), anyString(), any(byte[].class)))
                .thenReturn(CompletableFuture.completedFuture(null));

        PostOfficeProperties properties = new PostOfficeProperties();
        properties.getBusiness().setSendPrepareThreads(2);
        properties.getBusiness().setSendPrepareQueueCapacity(32);
        properties.getBusiness().setSendPrepareMaxWaitMs(1_500L);
        properties.getSendPermissionCache().setEnabled(false);

        MessageSendPermissionService permissionService = mock(MessageSendPermissionService.class);
        when(permissionService.check(any())).thenReturn(new MessageSendPermissionResult());

        GatewayMessageSender sender = newSender(queueAdapter, properties, permissionService);
        try {
            SendMessageResp resp = sender.sendMessageAsync(request("c-normal-1")).get(5, TimeUnit.SECONDS);

            assertTrue(resp.isAccepted());
            assertNotNull(resp.getServerMsgId());
            assertEquals(32D, registry.get("cheeseim.gateway.send.prepare.queue")
                    .tag("stat", "capacity").gauge().value());
            assertEquals(0D, registry.get("cheeseim.gateway.send.prepare.queue")
                    .tag("stat", "queued").gauge().value());
            assertEquals(1L, registry.get("cheeseim.gateway.send.prepare.wait").timer().count());
            verify(permissionService, times(1)).check(any());
            verify(queueAdapter, times(1)).sendAsync(anyString(), anyString(), any(byte[].class));
        } finally {
            sender.shutdown();
        }
    }

    @Test
    void fullSendPrepareQueueShouldRejectImmediatelyAndIncrementQueueFullMetric() throws Exception {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        when(queueAdapter.sendAsync(anyString(), anyString(), any(byte[].class)))
                .thenReturn(CompletableFuture.completedFuture(null));

        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger permissionCalls = new AtomicInteger();

        MessageSendPermissionService permissionService = request -> {
            if (permissionCalls.incrementAndGet() == 1) {
                firstStarted.countDown();
                try {
                    assertTrue(releaseFirst.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return new MessageSendPermissionResult();
        };

        PostOfficeProperties properties = new PostOfficeProperties();
        properties.getBusiness().setSendPrepareThreads(1);
        properties.getBusiness().setSendPrepareQueueCapacity(1);
        properties.getBusiness().setSendPrepareMaxWaitMs(5_000L);
        properties.getSendPermissionCache().setEnabled(false);

        GatewayMessageSender sender = newSender(queueAdapter, properties, permissionService);
        try {
            CompletableFuture<SendMessageResp> first = sender.sendMessageAsync(request("c-full-1"));
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS));

            CompletableFuture<SendMessageResp> queued = sender.sendMessageAsync(request("c-full-2"));
            assertEquals(1, sender.sendPrepareQueued());
            assertEquals(1D, registry.get("cheeseim.gateway.send.prepare.queue")
                    .tag("stat", "queued").gauge().value());

            CompletableFuture<SendMessageResp> overflow = sender.sendMessageAsync(request("c-full-3"));
            ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> overflow.get(2, TimeUnit.SECONDS));
            assertInstanceOf(RejectedExecutionException.class, ex.getCause());
            assertEquals(ErrorCode.SERVICE_UNAVAILABLE, GatewayErrorMapper.mapException(ex));
            assertEquals(1D, registry.get("cheeseim.gateway.event")
                    .tag("event", "send_prepare_queue_full").counter().count());

            releaseFirst.countDown();
            assertTrue(first.get(5, TimeUnit.SECONDS).isAccepted());
            assertTrue(queued.get(5, TimeUnit.SECONDS).isAccepted());
            assertEquals(2, permissionCalls.get());
            verify(queueAdapter, times(2)).sendAsync(anyString(), anyString(), any(byte[].class));
        } finally {
            releaseFirst.countDown();
            sender.shutdown();
        }
    }

    @Test
    void queuedTaskExceedingMaxWaitShouldFailFastWith1902WithoutDownstreamCallsOrFutureLeak() throws Exception {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        when(queueAdapter.sendAsync(anyString(), anyString(), any(byte[].class)))
                .thenReturn(CompletableFuture.completedFuture(null));

        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger permissionCalls = new AtomicInteger();

        MessageSendPermissionService permissionService = request -> {
            if (permissionCalls.incrementAndGet() == 1) {
                firstStarted.countDown();
                try {
                    assertTrue(releaseFirst.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return new MessageSendPermissionResult();
        };

        PostOfficeProperties properties = new PostOfficeProperties();
        properties.getBusiness().setSendPrepareThreads(1);
        properties.getBusiness().setSendPrepareQueueCapacity(4);
        properties.getBusiness().setSendPrepareMaxWaitMs(30L);
        properties.getSendPermissionCache().setEnabled(false);

        GatewayMessageSender sender = newSender(queueAdapter, properties, permissionService);
        try {
            CompletableFuture<SendMessageResp> first = sender.sendMessageAsync(request("c-timeout-1"));
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS));

            CompletableFuture<SendMessageResp> stale = sender.sendMessageAsync(request("c-timeout-2"));
            Thread.sleep(70L);
            releaseFirst.countDown();

            assertTrue(first.get(5, TimeUnit.SECONDS).isAccepted());

            ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> stale.get(5, TimeUnit.SECONDS));
            BusinessException businessException = assertInstanceOf(BusinessException.class, ex.getCause());
            assertEquals(ErrorCode.SERVICE_UNAVAILABLE, businessException.getErrorCode());
            assertEquals(ErrorCode.SERVICE_UNAVAILABLE, GatewayErrorMapper.mapException(ex));

            assertEquals(1D, registry.get("cheeseim.gateway.event")
                    .tag("event", "send_prepare_queue_timeout").counter().count());
            assertEquals(2L, registry.get("cheeseim.gateway.send.prepare.wait").timer().count());
            assertEquals(1, permissionCalls.get());
            verify(queueAdapter, times(1)).sendAsync(anyString(), anyString(), any(byte[].class));
        } finally {
            releaseFirst.countDown();
            sender.shutdown();
        }
    }

    @Test
    void nonPositiveMaxWaitShouldDisableQueueWaitTimeoutCheck() throws Exception {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        when(queueAdapter.sendAsync(anyString(), anyString(), any(byte[].class)))
                .thenReturn(CompletableFuture.completedFuture(null));

        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger permissionCalls = new AtomicInteger();

        MessageSendPermissionService permissionService = request -> {
            if (permissionCalls.incrementAndGet() == 1) {
                firstStarted.countDown();
                try {
                    assertTrue(releaseFirst.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return new MessageSendPermissionResult();
        };

        PostOfficeProperties properties = new PostOfficeProperties();
        properties.getBusiness().setSendPrepareThreads(1);
        properties.getBusiness().setSendPrepareQueueCapacity(4);
        properties.getBusiness().setSendPrepareMaxWaitMs(0L);
        properties.getSendPermissionCache().setEnabled(false);

        GatewayMessageSender sender = newSender(queueAdapter, properties, permissionService);
        try {
            CompletableFuture<SendMessageResp> first = sender.sendMessageAsync(request("c-notimeout-1"));
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS));

            CompletableFuture<SendMessageResp> second = sender.sendMessageAsync(request("c-notimeout-2"));
            Thread.sleep(50L);
            releaseFirst.countDown();

            assertTrue(first.get(5, TimeUnit.SECONDS).isAccepted());
            assertTrue(second.get(5, TimeUnit.SECONDS).isAccepted());
            assertEquals(2, permissionCalls.get());
            assertEquals(2L, registry.get("cheeseim.gateway.send.prepare.wait").timer().count());
            verify(queueAdapter, times(2)).sendAsync(anyString(), anyString(), any(byte[].class));
        } finally {
            releaseFirst.countDown();
            sender.shutdown();
        }
    }

    private static GatewayMessageSender newSender(
            QueueAdapter queueAdapter,
            PostOfficeProperties properties,
            MessageSendPermissionService permissionService) {
        GatewayMessageSender sender = new GatewayMessageSender(queueAdapter, properties, null, null);
        ReflectionTestUtils.setField(sender, "messageSendPermissionService", permissionService);
        return sender;
    }

    private static SendMessageReq request(String clientMsgId) {
        Message message = new Message();
        message.setSenderId("user-1");
        message.setReceiverId("user-2");
        message.setClientMsgId(clientMsgId);
        message.setChatType(ChatType.PRIVATE);
        message.setContentType(ContentType.TEXT);
        message.setContent("hello".getBytes(StandardCharsets.UTF_8));
        return new SendMessageReq(message);
    }
}
