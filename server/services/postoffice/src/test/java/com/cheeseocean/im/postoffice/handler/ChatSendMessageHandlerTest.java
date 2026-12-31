package com.cheeseocean.im.postoffice.handler;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ConnectionState;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionResult;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionService;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ProtoMessageMapper;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.postoffice.config.PostOfficeProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionSessionGuard;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ChatSendMessageHandler} 过载保护、1902 映射与限频告警日志单元测试。
 *
 * @author xxxcrel
 */
class ChatSendMessageHandlerTest {

    private SimpleMeterRegistry registry;
    private Logger postofficeLogger;
    private Level originalLevel;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        Metrics.addRegistry(registry);

        postofficeLogger = (Logger) CommonLoggers.POSTOFFICE;
        originalLevel = postofficeLogger.getLevel();
        postofficeLogger.setLevel(Level.WARN);
        appender = new ListAppender<>();
        appender.start();
        postofficeLogger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        postofficeLogger.detachAppender(appender);
        postofficeLogger.setLevel(originalLevel);

        Metrics.removeRegistry(registry);
        registry.close();
    }

    @Test
    void sendPrepareQueueFullShouldReturn1902IncrementMetricAndRateLimitWarnWithoutStacktrace() throws Exception {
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
        properties.getBusiness().setPermissionBatchEnabled(false);
        properties.getSendPermissionCache().setEnabled(false);

        GatewayMessageSender sender = new GatewayMessageSender(queueAdapter, properties, null, null);
        ReflectionTestUtils.setField(sender, "messageSendPermissionService", permissionService);

        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        doNothing().when(guard).ensureSessionActive(any(UserConnection.class));
        ChatSendMessageHandler handler = new ChatSendMessageHandler(guard, properties, sender, null, null);
        UserConnection conn = connection();

        try {
            CompletableFuture<MessageHandler.HandleResult> first =
                    handler.handleAsync(conn, envelope(message("c-qfull-1")));
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS));

            CompletableFuture<MessageHandler.HandleResult> queued =
                    handler.handleAsync(conn, envelope(message("c-qfull-2")));

            for (int i = 0; i < 5; i++) {
                MessageHandler.HandleResult rejected =
                        handler.handleAsync(conn, envelope(message("c-qfull-ov-" + i))).get(5, TimeUnit.SECONDS);
                assertFalse(rejected.isSuccess());
                assertFalse(rejected.isShouldClose());
                assertEquals(ErrorCode.SERVICE_UNAVAILABLE.getCode(), errorCode(rejected));
            }

            assertEquals(5D, registry.get("cheeseim.gateway.event")
                    .tag("event", "send_prepare_queue_full").counter().count());

            List<ILoggingEvent> errors = appender.list.stream()
                    .filter(e -> e.getLevel() == Level.ERROR)
                    .toList();
            List<ILoggingEvent> warns = appender.list.stream()
                    .filter(e -> e.getLevel() == Level.WARN
                            && e.getFormattedMessage().contains("event=chat_send_overloaded"))
                    .toList();
            assertTrue(errors.isEmpty(), "Overload rejections must not emit ERROR stacktrace storm");
            assertEquals(1, warns.size(), "Burst overloads within 1s must emit at most 1 WARN");
            assertTrue(warns.get(0).getFormattedMessage().contains("reason=send_prepare_queue_full"));
            assertTrue(warns.get(0).getFormattedMessage().contains("suppressed=0"));
            assertNull(warns.get(0).getThrowableProxy(), "Overload WARN must not attach stacktrace");

            releaseFirst.countDown();
            assertTrue(first.get(5, TimeUnit.SECONDS).isSuccess());
            assertTrue(queued.get(5, TimeUnit.SECONDS).isSuccess());
            assertEquals(0, conn.getInflightSendCount());
            assertEquals(2, permissionCalls.get());
            verify(queueAdapter, times(2)).sendAsync(anyString(), anyString(), any(byte[].class));
        } finally {
            releaseFirst.countDown();
            sender.shutdown();
        }
    }

    @Test
    void sendPrepareQueueTimeoutShouldReturn1902WithoutDownstreamCallsOrFutureLeak() throws Exception {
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
        properties.getBusiness().setPermissionBatchEnabled(false);
        properties.getSendPermissionCache().setEnabled(false);

        GatewayMessageSender sender = new GatewayMessageSender(queueAdapter, properties, null, null);
        ReflectionTestUtils.setField(sender, "messageSendPermissionService", permissionService);

        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        doNothing().when(guard).ensureSessionActive(any(UserConnection.class));
        ChatSendMessageHandler handler = new ChatSendMessageHandler(guard, properties, sender, null, null);
        UserConnection conn = connection();

        try {
            CompletableFuture<MessageHandler.HandleResult> first =
                    handler.handleAsync(conn, envelope(message("c-to-1")));
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS));

            CompletableFuture<MessageHandler.HandleResult> timedOut =
                    handler.handleAsync(conn, envelope(message("c-to-2")));
            Thread.sleep(70L);
            releaseFirst.countDown();

            assertTrue(first.get(5, TimeUnit.SECONDS).isSuccess());
            MessageHandler.HandleResult timeoutResult = timedOut.get(5, TimeUnit.SECONDS);

            assertFalse(timeoutResult.isSuccess());
            assertFalse(timeoutResult.isShouldClose());
            assertEquals(ErrorCode.SERVICE_UNAVAILABLE.getCode(), errorCode(timeoutResult));
            assertEquals(0, conn.getInflightSendCount());
            assertEquals(1D, registry.get("cheeseim.gateway.event")
                    .tag("event", "send_prepare_queue_timeout").counter().count());
            assertEquals(1, permissionCalls.get());
            verify(queueAdapter, times(1)).sendAsync(anyString(), anyString(), any(byte[].class));

            List<ILoggingEvent> errors = appender.list.stream()
                    .filter(e -> e.getLevel() == Level.ERROR)
                    .toList();
            List<ILoggingEvent> warns = appender.list.stream()
                    .filter(e -> e.getLevel() == Level.WARN
                            && e.getFormattedMessage().contains("event=chat_send_overloaded"))
                    .toList();
            assertTrue(errors.isEmpty());
            assertEquals(1, warns.size());
            assertTrue(warns.get(0).getFormattedMessage().contains("reason=send_prepare_queue_timeout"));
            assertNull(warns.get(0).getThrowableProxy());
        } finally {
            releaseFirst.countDown();
            sender.shutdown();
        }
    }

    @Test
    void overloadRateLimiterShouldReportSuppressedCountInNextWindowAndPreserveErrorLogsForUnexpectedFailures() {
        GatewayMessageSender sender = mock(GatewayMessageSender.class);
        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        doNothing().when(guard).ensureSessionActive(any(UserConnection.class));

        ChatSendMessageHandler handler = new ChatSendMessageHandler(guard, new PostOfficeProperties(), sender, null, null);
        UserConnection conn = connection();

        when(sender.sendMessageAsync(any()))
                .thenReturn(CompletableFuture.failedFuture(
                        new CompletionException(new RejectedExecutionException("full"))));
        for (int i = 0; i < 6; i++) {
            MessageHandler.HandleResult res = handler.handleAsync(conn, envelope(message("c-rl-async-" + i))).join();
            assertEquals(ErrorCode.SERVICE_UNAVAILABLE.getCode(), errorCode(res));
        }

        doThrow(new RejectedExecutionException("sync-full"))
                .when(sender).sendMessageAsync(any());
        for (int i = 0; i < 4; i++) {
            MessageHandler.HandleResult res = handler.handleAsync(conn, envelope(message("c-rl-sync-" + i))).join();
            assertEquals(ErrorCode.SERVICE_UNAVAILABLE.getCode(), errorCode(res));
        }

        List<ILoggingEvent> firstWindowWarns = appender.list.stream()
                .filter(e -> e.getLevel() == Level.WARN
                        && e.getFormattedMessage().contains("event=chat_send_overloaded"))
                .toList();
        assertEquals(1, firstWindowWarns.size());
        assertTrue(firstWindowWarns.get(0).getFormattedMessage().contains("suppressed=0"));
        assertNull(firstWindowWarns.get(0).getThrowableProxy());

        // 将上次告警时间回退 2 秒模拟进入下一个 1 秒窗口，校验 suppressed=9 被准确上报并清零
        AtomicLong lastOverloadLogNanos =
                (AtomicLong) ReflectionTestUtils.getField(handler, "lastOverloadLogNanos");
        lastOverloadLogNanos.set(System.nanoTime() - TimeUnit.SECONDS.toNanos(2L));

        doReturn(CompletableFuture.failedFuture(
                new CompletionException(new BusinessException(
                        ErrorCode.SERVICE_UNAVAILABLE, "Send prepare queue wait timeout"))))
                .when(sender).sendMessageAsync(any());
        MessageHandler.HandleResult nextWindowRes = handler.handleAsync(conn, envelope(message("c-rl-next"))).join();
        assertEquals(ErrorCode.SERVICE_UNAVAILABLE.getCode(), errorCode(nextWindowRes));

        List<ILoggingEvent> allWarns = appender.list.stream()
                .filter(e -> e.getLevel() == Level.WARN
                        && e.getFormattedMessage().contains("event=chat_send_overloaded"))
                .toList();
        assertEquals(2, allWarns.size());
        assertTrue(allWarns.get(1).getFormattedMessage().contains("reason=send_prepare_queue_timeout"));
        assertTrue(allWarns.get(1).getFormattedMessage().contains("suppressed=9"));
        assertNull(allWarns.get(1).getThrowableProxy());

        // 非过载的真实异常仍按 ERROR 输出
        doReturn(CompletableFuture.failedFuture(new IllegalStateException("unexpected-boom")))
                .when(sender).sendMessageAsync(any());
        MessageHandler.HandleResult unexpectedRes = handler.handleAsync(conn, envelope(message("c-err-1"))).join();
        assertEquals(ErrorCode.INTERNAL_ERROR.getCode(), errorCode(unexpectedRes));

        List<ILoggingEvent> errors = appender.list.stream()
                .filter(e -> e.getLevel() == Level.ERROR)
                .toList();
        assertEquals(1, errors.size());
        assertTrue(errors.get(0).getFormattedMessage().contains("event=chat_send_async_failed"));
        assertEquals(0, conn.getInflightSendCount());
    }

    private static int errorCode(MessageHandler.HandleResult result) {
        return ((Number) ((Map<?, ?>) result.getResponseEnvelope().getBody()).get("code")).intValue();
    }

    private static ClientEnvelope envelope(Message message) {
        ClientEnvelope envelope = new ClientEnvelope();
        envelope.setCommand(CommandType.CHAT_SEND);
        envelope.setRequestId("req-" + message.getClientMsgId());
        envelope.setBody(ProtoMessageMapper.toProto(message).toByteArray());
        return envelope;
    }

    private static Message message(String clientMsgId) {
        Message message = new Message();
        message.setClientMsgId(clientMsgId);
        message.setReceiverId("user-2");
        message.setContent("hello".getBytes(StandardCharsets.UTF_8));
        message.setContentType(ContentType.TEXT);
        message.setChatType(ChatType.PRIVATE);
        return message;
    }

    private static UserConnection connection() {
        UserConnection connection = new UserConnection();
        connection.setConnectionId("conn-1");
        connection.setUserId("user-1");
        connection.markAuthenticated();
        connection.setSessionId("session-1");
        connection.setPlatformType(PlatformType.IOS);
        connection.setState(ConnectionState.AUTHENTICATED);
        return connection;
    }
}
