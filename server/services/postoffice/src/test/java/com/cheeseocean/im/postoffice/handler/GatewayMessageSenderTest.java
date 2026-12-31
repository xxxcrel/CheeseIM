package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SendMessageReq;
import com.cheeseocean.im.common.api.dto.message.SendMessageResp;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionRequest;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionResult;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionService;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.send.MessageContentFilter;
import com.cheeseocean.im.postoffice.config.PostOfficeProperties;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link GatewayMessageSender} 统一发送管线异步单聊权限微批、有界 {@code send-prepare} 队列过载保护与观测指标单元测试。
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

        AtomicInteger batchCalls = new AtomicInteger();
        MessageSendPermissionService permissionService = new MessageSendPermissionService() {
            @Override
            public MessageSendPermissionResult check(MessageSendPermissionRequest request) {
                throw new AssertionError("expected checkBatch");
            }

            @Override
            public List<MessageSendPermissionResult> checkBatch(List<MessageSendPermissionRequest> requests) {
                batchCalls.incrementAndGet();
                List<MessageSendPermissionResult> results = new ArrayList<>(requests.size());
                for (int i = 0; i < requests.size(); i++) {
                    results.add(new MessageSendPermissionResult());
                }
                return results;
            }
        };

        GatewayMessageSender sender = newSender(queueAdapter, properties, permissionService, null);
        try {
            SendMessageResp resp = sender.sendMessageAsync(request("c-normal-1")).get(5, TimeUnit.SECONDS);

            assertTrue(resp.isAccepted());
            assertNotNull(resp.getServerMsgId());
            assertEquals(32D, registry.get("cheeseim.gateway.send.prepare.queue")
                    .tag("stat", "capacity").gauge().value());
            assertEquals(0D, registry.get("cheeseim.gateway.send.prepare.queue")
                    .tag("stat", "queued").gauge().value());
            assertEquals(1L, registry.get("cheeseim.gateway.send.prepare.wait").timer().count());
            assertEquals(1, batchCalls.get());
            verify(queueAdapter, times(1)).sendAsync(anyString(), anyString(), any(byte[].class));
        } finally {
            sender.shutdown();
        }
    }

    @Test
    void unifiedPipelineAsyncSingleChatPermissionAndL1HitShouldPreserveContentFilterDndAndBrokerAck()
            throws Exception {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        when(queueAdapter.sendAsync(anyString(), anyString(), any(byte[].class)))
                .thenReturn(CompletableFuture.completedFuture(null));

        AtomicInteger filterCalls = new AtomicInteger();
        MessageContentFilter contentFilter = (message, conversationId) -> {
            filterCalls.incrementAndGet();
            String body = new String(message.getContent(), StandardCharsets.UTF_8);
            return body.contains("forbidden")
                    ? MessageContentFilter.FilterDecision.block(42L)
                    : MessageContentFilter.FilterDecision.allow();
        };

        AtomicInteger batchCalls = new AtomicInteger();
        MessageSendPermissionService permissionService = new MessageSendPermissionService() {
            @Override
            public MessageSendPermissionResult check(MessageSendPermissionRequest request) {
                throw new AssertionError("expected checkBatch");
            }

            @Override
            public List<MessageSendPermissionResult> checkBatch(List<MessageSendPermissionRequest> requests) {
                batchCalls.incrementAndGet();
                List<MessageSendPermissionResult> results = new ArrayList<>(requests.size());
                for (int i = 0; i < requests.size(); i++) {
                    results.add(MessageSendPermissionResult.allow(
                            ReceiveOption.RECEIVE.getCode(),
                            ReceiveOption.DO_NOT_DISTURB.getCode()));
                }
                return results;
            }
        };

        PostOfficeProperties properties = new PostOfficeProperties();
        properties.getBusiness().setSendPrepareThreads(2);
        properties.getBusiness().setPermissionBatchEnabled(true);
        properties.getBusiness().setPermissionBatchLingerMs(2L);
        properties.getSendPermissionCache().setEnabled(true);
        properties.getSendPermissionCache().setTtlMs(5_000L);

        GatewayMessageSender sender = newSender(queueAdapter, properties, permissionService, contentFilter);
        try {
            // 1. 首次 L1 miss -> 经 checkBatch 异步检查，验证 DND 改写 needOfflinePush=false 且走统一管线入队
            SendMessageReq firstReq = request("c-dnd-1", "user-1", "user-2", "hello");
            SendMessageResp firstResp = sender.sendMessageAsync(firstReq).get(5, TimeUnit.SECONDS);
            assertTrue(firstResp.isAccepted());
            assertNotNull(firstResp.getServerMsgId());
            assertNotNull(firstReq.getMsg().getOptions());
            assertFalse(firstReq.getMsg().getOptions().getNeedOfflinePush());
            assertEquals(1, batchCalls.get());
            assertEquals(1, filterCalls.get());

            // 2. 第二次命中 L1 缓存（零 RPC）-> 仍经统一管线执行内容过滤、DND 与 broker ACK，绝不旁路队列
            SendMessageReq secondReq = request("c-dnd-2", "user-1", "user-2", "world");
            SendMessageResp secondResp = sender.sendMessageAsync(secondReq).get(5, TimeUnit.SECONDS);
            assertTrue(secondResp.isAccepted());
            assertNotNull(secondResp.getServerMsgId());
            assertFalse(secondReq.getMsg().getOptions().getNeedOfflinePush());
            assertEquals(1, batchCalls.get(), "L1 cache hit must not call checkBatch again");
            assertEquals(2, filterCalls.get(), "L1 cache hit must still run content filter in unified pipeline");

            // 3. L1 缓存已热时发送违规文本 -> 内容过滤仍在统一管线内阻断，不发布队列
            SendMessageReq blockedReq = request("c-blocked-content", "user-1", "user-2", "forbidden payload");
            SendMessageResp blockedResp = sender.sendMessageAsync(blockedReq).get(5, TimeUnit.SECONDS);
            assertFalse(blockedResp.isAccepted());
            assertEquals(ErrorCode.MSG_CONTENT_BLOCKED.getCode(), blockedResp.getErrorCode());
            assertNull(blockedReq.getMsg().getServerMsgId());
            assertEquals(1, batchCalls.get());
            assertEquals(3, filterCalls.get());
            verify(queueAdapter, times(2)).sendAsync(anyString(), anyString(), any(byte[].class));
        } finally {
            sender.shutdown();
        }
    }

    @Test
    void asyncPermissionBatcherShouldNotBlockSendPrepareThreadDuringSlowPermissionRpc() throws Exception {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        when(queueAdapter.sendAsync(anyString(), anyString(), any(byte[].class)))
                .thenReturn(CompletableFuture.completedFuture(null));

        CountDownLatch slowRpcStarted = new CountDownLatch(1);
        CountDownLatch releaseSlowRpc = new CountDownLatch(1);
        MessageSendPermissionService permissionService = new MessageSendPermissionService() {
            @Override
            public MessageSendPermissionResult check(MessageSendPermissionRequest request) {
                throw new AssertionError("expected checkBatch");
            }

            @Override
            public List<MessageSendPermissionResult> checkBatch(List<MessageSendPermissionRequest> requests) {
                slowRpcStarted.countDown();
                try {
                    assertTrue(releaseSlowRpc.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                List<MessageSendPermissionResult> results = new ArrayList<>(requests.size());
                for (int i = 0; i < requests.size(); i++) {
                    results.add(MessageSendPermissionResult.allow(0, 0));
                }
                return results;
            }
        };

        MessageContentFilter contentFilter = (message, conversationId) -> {
            String body = new String(message.getContent(), StandardCharsets.UTF_8);
            return body.contains("reject-fast")
                    ? MessageContentFilter.FilterDecision.block(99L)
                    : MessageContentFilter.FilterDecision.allow();
        };

        PostOfficeProperties properties = new PostOfficeProperties();
        properties.getBusiness().setSendPrepareThreads(1);
        properties.getBusiness().setSendPrepareQueueCapacity(8);
        properties.getBusiness().setPermissionBatchEnabled(true);
        properties.getBusiness().setPermissionBatchLingerMs(0L);

        GatewayMessageSender sender = newSender(queueAdapter, properties, permissionService, contentFilter);
        try {
            CompletableFuture<SendMessageResp> slowSend = sender.sendMessageAsync(
                    request("c-slow-perm", "user-1", "user-2", "normal"));
            assertTrue(slowRpcStarted.await(3, TimeUnit.SECONDS));

            // 唯一 send-prepare 线程在入队权限微批后已立即释放，第二条消息可直接完成而无需等待慢 RPC。
            SendMessageResp fastRejected = sender.sendMessageAsync(
                    request("c-fast-reject", "user-1", "user-3", "reject-fast"))
                    .get(2, TimeUnit.SECONDS);
            assertFalse(fastRejected.isAccepted());
            assertEquals(ErrorCode.MSG_CONTENT_BLOCKED.getCode(), fastRejected.getErrorCode());
            assertFalse(slowSend.isDone());

            releaseSlowRpc.countDown();
            assertTrue(slowSend.get(5, TimeUnit.SECONDS).isAccepted());
            verify(queueAdapter, times(1)).sendAsync(anyString(), anyString(), any(byte[].class));
        } finally {
            releaseSlowRpc.countDown();
            sender.shutdown();
        }
    }

    @Test
    void blockedSingleChatPermissionShouldFailClosedWithoutPublishingOrCaching() throws Exception {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        when(queueAdapter.sendAsync(anyString(), anyString(), any(byte[].class)))
                .thenReturn(CompletableFuture.completedFuture(null));

        AtomicInteger batchCalls = new AtomicInteger();
        MessageSendPermissionService permissionService = new MessageSendPermissionService() {
            @Override
            public MessageSendPermissionResult check(MessageSendPermissionRequest request) {
                throw new AssertionError("expected checkBatch");
            }

            @Override
            public List<MessageSendPermissionResult> checkBatch(List<MessageSendPermissionRequest> requests) {
                batchCalls.incrementAndGet();
                List<MessageSendPermissionResult> results = new ArrayList<>(requests.size());
                for (int i = 0; i < requests.size(); i++) {
                    results.add(MessageSendPermissionResult.blocked(0, 0));
                }
                return results;
            }
        };

        PostOfficeProperties properties = new PostOfficeProperties();
        properties.getBusiness().setPermissionBatchEnabled(true);
        properties.getBusiness().setPermissionBatchLingerMs(0L);
        properties.getSendPermissionCache().setEnabled(true);
        properties.getSendPermissionCache().setTtlMs(5_000L);

        GatewayMessageSender sender = newSender(queueAdapter, properties, permissionService, null);
        try {
            SendMessageResp first = sender.sendMessageAsync(request("c-blk-1")).get(5, TimeUnit.SECONDS);
            assertFalse(first.isAccepted());
            assertEquals(ErrorCode.MSG_SEND_FAILED.getCode(), first.getErrorCode());
            assertNull(first.getServerMsgId());

            SendMessageResp second = sender.sendMessageAsync(request("c-blk-2")).get(5, TimeUnit.SECONDS);
            assertFalse(second.isAccepted());
            assertEquals(ErrorCode.MSG_SEND_FAILED.getCode(), second.getErrorCode());
            assertEquals(2, batchCalls.get(), "blocked permission must not be cached");
            verify(queueAdapter, never()).sendAsync(anyString(), anyString(), any(byte[].class));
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
        AtomicInteger filterCalls = new AtomicInteger();

        MessageContentFilter blockingFilter = (message, conversationId) -> {
            if (filterCalls.incrementAndGet() == 1) {
                firstStarted.countDown();
                try {
                    assertTrue(releaseFirst.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return MessageContentFilter.FilterDecision.allow();
        };

        AtomicInteger permissionCalls = new AtomicInteger();
        MessageSendPermissionService permissionService = request -> {
            permissionCalls.incrementAndGet();
            return new MessageSendPermissionResult();
        };

        PostOfficeProperties properties = new PostOfficeProperties();
        properties.getBusiness().setSendPrepareThreads(1);
        properties.getBusiness().setSendPrepareQueueCapacity(1);
        properties.getBusiness().setSendPrepareMaxWaitMs(5_000L);
        properties.getSendPermissionCache().setEnabled(false);

        GatewayMessageSender sender = newSender(queueAdapter, properties, permissionService, blockingFilter);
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
        AtomicInteger filterCalls = new AtomicInteger();

        MessageContentFilter blockingFilter = (message, conversationId) -> {
            if (filterCalls.incrementAndGet() == 1) {
                firstStarted.countDown();
                try {
                    assertTrue(releaseFirst.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return MessageContentFilter.FilterDecision.allow();
        };

        AtomicInteger permissionCalls = new AtomicInteger();
        MessageSendPermissionService permissionService = request -> {
            permissionCalls.incrementAndGet();
            return new MessageSendPermissionResult();
        };

        PostOfficeProperties properties = new PostOfficeProperties();
        properties.getBusiness().setSendPrepareThreads(1);
        properties.getBusiness().setSendPrepareQueueCapacity(4);
        properties.getBusiness().setSendPrepareMaxWaitMs(30L);
        properties.getSendPermissionCache().setEnabled(false);

        GatewayMessageSender sender = newSender(queueAdapter, properties, permissionService, blockingFilter);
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
        AtomicInteger filterCalls = new AtomicInteger();

        MessageContentFilter blockingFilter = (message, conversationId) -> {
            if (filterCalls.incrementAndGet() == 1) {
                firstStarted.countDown();
                try {
                    assertTrue(releaseFirst.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return MessageContentFilter.FilterDecision.allow();
        };

        AtomicInteger permissionCalls = new AtomicInteger();
        MessageSendPermissionService permissionService = request -> {
            permissionCalls.incrementAndGet();
            return new MessageSendPermissionResult();
        };

        PostOfficeProperties properties = new PostOfficeProperties();
        properties.getBusiness().setSendPrepareThreads(1);
        properties.getBusiness().setSendPrepareQueueCapacity(4);
        properties.getBusiness().setSendPrepareMaxWaitMs(0L);
        properties.getSendPermissionCache().setEnabled(false);

        GatewayMessageSender sender = newSender(queueAdapter, properties, permissionService, blockingFilter);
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

    @SuppressWarnings("unchecked")
    private static GatewayMessageSender newSender(
            QueueAdapter queueAdapter,
            PostOfficeProperties properties,
            MessageSendPermissionService permissionService,
            MessageContentFilter contentFilter) {
        ObjectProvider<MessageContentFilter> filterProvider = null;
        if (contentFilter != null) {
            filterProvider = mock(ObjectProvider.class);
            when(filterProvider.getIfAvailable()).thenReturn(contentFilter);
        }
        GatewayMessageSender sender = new GatewayMessageSender(queueAdapter, properties, filterProvider, null);
        ReflectionTestUtils.setField(sender, "messageSendPermissionService", permissionService);
        return sender;
    }

    private static SendMessageReq request(String clientMsgId) {
        return request(clientMsgId, "user-1", "user-2", "hello");
    }

    private static SendMessageReq request(
            String clientMsgId,
            String senderId,
            String receiverId,
            String text) {
        Message message = new Message();
        message.setSenderId(senderId);
        message.setReceiverId(receiverId);
        message.setClientMsgId(clientMsgId);
        message.setChatType(ChatType.PRIVATE);
        message.setContentType(ContentType.TEXT);
        message.setContent(text.getBytes(StandardCharsets.UTF_8));
        return new SendMessageReq(message);
    }
}
