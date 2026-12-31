package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ConnectionState;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionResult;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionService;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ProtoMessageMapper;
import com.cheeseocean.im.common.api.protocol.QueueMessageMapper;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.postoffice.config.PostOfficeProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionSessionGuard;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ChatSendMessageHandler} 与 {@link GatewayMessageSender} 异步发送管线单元测试。
 *
 * @author xxxcrel
 */
class ChatMessageHandlerAsyncTest {

    @Test
    void asyncSendShouldNotBlockUntilBrokerAckAndShouldReleaseInflightOnCompletion() throws Exception {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        CompletableFuture<Void> brokerAck = new CompletableFuture<>();
        when(queueAdapter.sendAsync(anyString(), anyString(), any(byte[].class))).thenReturn(brokerAck);

        GatewayMessageSender localSend = createGatewayMessageSender(queueAdapter);
        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        doNothing().when(guard).ensureSessionActive(any(UserConnection.class));

        PostOfficeProperties properties = new PostOfficeProperties();
        ChatSendMessageHandler handler = new ChatSendMessageHandler(guard, properties, localSend, null, null);
        UserConnection conn = connection();

        Message clientMessage = message("user-2", "c-1");
        ClientEnvelope envelope = envelope(clientMessage);
        envelope.setGatewayRecvAtMs(1234L);

        try {
            CompletableFuture<MessageHandler.HandleResult> future = handler.handleAsync(conn, envelope);
            ArgumentCaptor<byte[]> payload = ArgumentCaptor.forClass(byte[].class);
            verify(queueAdapter, timeout(1000)).sendAsync(anyString(), anyString(), payload.capture());
            Message queuedMsg = QueueMessageMapper.parse(payload.getValue());
            assertEquals(1234L, queuedMsg.getGatewayRecvAtMs());
            assertNotNull(queuedMsg.getServerMsgId());
            assertTrue(queuedMsg.getServerMsgId().startsWith("msg_"));

            assertFalse(future.isDone());
            assertEquals(1, conn.getInflightSendCount());

            brokerAck.complete(null);
            MessageHandler.HandleResult result = future.join();

            assertTrue(result.isSuccess());
            assertEquals(CommandType.CHAT_SEND_ACK, result.getResponseEnvelope().getCommand());
            assertEquals(0, conn.getInflightSendCount());
        } finally {
            localSend.shutdown();
        }
    }

    @Test
    void asyncSendFailureShouldReleaseInflightWithoutClosingConnection() {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        CompletableFuture<Void> brokerAck = new CompletableFuture<>();
        when(queueAdapter.sendAsync(anyString(), anyString(), any(byte[].class))).thenReturn(brokerAck);

        GatewayMessageSender localSend = createGatewayMessageSender(queueAdapter);
        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        doNothing().when(guard).ensureSessionActive(any(UserConnection.class));

        ChatSendMessageHandler handler = new ChatSendMessageHandler(guard, new PostOfficeProperties(), localSend, null, null);
        UserConnection conn = connection();

        try {
            CompletableFuture<MessageHandler.HandleResult> future = handler.handleAsync(conn, envelope(message("user-2", "c-2")));
            brokerAck.completeExceptionally(new IllegalStateException("broker timeout"));

            MessageHandler.HandleResult result = future.join();
            assertFalse(result.isSuccess());
            assertFalse(result.isShouldClose());
            assertEquals(CommandType.ERROR, result.getResponseEnvelope().getCommand());
            assertEquals(0, conn.getInflightSendCount());
        } finally {
            localSend.shutdown();
        }
    }

    @Test
    void shouldRejectWith429WhenPerConnectionInflightLimitReached() {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        CompletableFuture<Void> firstAck = new CompletableFuture<>();
        when(queueAdapter.sendAsync(anyString(), anyString(), any(byte[].class))).thenReturn(firstAck);

        GatewayMessageSender localSend = createGatewayMessageSender(queueAdapter);
        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        doNothing().when(guard).ensureSessionActive(any(UserConnection.class));

        PostOfficeProperties properties = new PostOfficeProperties();
        properties.getMessageLimits().setMaxInflightSendsPerConn(1);
        ChatSendMessageHandler handler = new ChatSendMessageHandler(guard, properties, localSend, null, null);
        UserConnection conn = connection();

        try {
            CompletableFuture<MessageHandler.HandleResult> first = handler.handleAsync(conn, envelope(message("user-2", "c-1")));
            CompletableFuture<MessageHandler.HandleResult> second = handler.handleAsync(conn, envelope(message("user-2", "c-2")));

            assertTrue(second.isDone());
            MessageHandler.HandleResult rejected = second.join();
            assertFalse(rejected.isSuccess());
            assertEquals(CommandType.ERROR, rejected.getResponseEnvelope().getCommand());
            assertEquals(1, conn.getInflightSendCount());

            firstAck.complete(null);
            assertTrue(first.join().isSuccess());
            assertEquals(0, conn.getInflightSendCount());
        } finally {
            localSend.shutdown();
        }
    }

    @Test
    void rejectedAsyncSendShouldReleaseInflightCounterWithoutLeaking() {
        GatewayMessageSender rejectingSender = mock(GatewayMessageSender.class);
        when(rejectingSender.sendMessageAsync(any()))
                .thenReturn(CompletableFuture.failedFuture(new java.util.concurrent.RejectedExecutionException("pool full")));
        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        doNothing().when(guard).ensureSessionActive(any(UserConnection.class));

        ChatSendMessageHandler handler = new ChatSendMessageHandler(guard, new PostOfficeProperties(), rejectingSender, null, null);
        UserConnection conn = connection();

        MessageHandler.HandleResult result = handler.handleAsync(conn, envelope(message("user-2", "c-rej-1"))).join();
        assertFalse(result.isSuccess());
        assertFalse(result.isShouldClose());
        assertEquals(CommandType.ERROR, result.getResponseEnvelope().getCommand());
        assertEquals(
                ErrorCode.SERVICE_UNAVAILABLE.getCode(),
                ((Number) ((Map<?, ?>) result.getResponseEnvelope().getBody()).get("code")).intValue());
        assertEquals(0, conn.getInflightSendCount());
    }

    @Test
    void delayedBrokerAckBurstReleaseShouldCompleteAll2000MessagesWithoutRejectionOrInflightLeak() throws Exception {
        int burstSize = 2_000;
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        List<CompletableFuture<Void>> pendingBrokerAcks = new CopyOnWriteArrayList<>();
        CountDownLatch allPublished = new CountDownLatch(burstSize);

        when(queueAdapter.sendAsync(anyString(), anyString(), any(byte[].class))).thenAnswer(invocation -> {
            CompletableFuture<Void> ack = new CompletableFuture<>();
            pendingBrokerAcks.add(ack);
            allPublished.countDown();
            return ack;
        });

        PostOfficeProperties properties = new PostOfficeProperties();
        // 解除单连接 16 条上限以测试单连接/多连接累计 2000 条并发在途突发释放，同时设置极小的历史 completion 配置验证已无影响
        properties.getMessageLimits().setMaxInflightSendsPerConn(burstSize);
        properties.getBusiness().setSendCompletionThreads(1);
        properties.getBusiness().setSendCompletionQueueCapacity(1);

        GatewayMessageSender localSend = createGatewayMessageSender(queueAdapter, properties);
        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        doNothing().when(guard).ensureSessionActive(any(UserConnection.class));

        ChatSendMessageHandler handler = new ChatSendMessageHandler(guard, properties, localSend, null, null);
        UserConnection conn = connection();

        try {
            List<CompletableFuture<MessageHandler.HandleResult>> responseFutures = new ArrayList<>(burstSize);
            for (int i = 0; i < burstSize; i++) {
                responseFutures.add(handler.handleAsync(conn, envelope(message("user-2", "c-burst-" + i))));
            }

            assertTrue(allPublished.await(10, TimeUnit.SECONDS), "all 2000 messages should reach publishAsync");
            assertEquals(burstSize, pendingBrokerAcks.size());
            assertEquals(burstSize, conn.getInflightSendCount());
            for (CompletableFuture<MessageHandler.HandleResult> future : responseFutures) {
                assertFalse(future.isDone());
            }

            // 一次性集中释放全部 2,000 个延迟 broker ACK
            for (CompletableFuture<Void> brokerAck : pendingBrokerAcks) {
                brokerAck.complete(null);
            }

            CompletableFuture.allOf(responseFutures.toArray(new CompletableFuture<?>[0]))
                    .get(10, TimeUnit.SECONDS);

            for (int i = 0; i < burstSize; i++) {
                MessageHandler.HandleResult result = responseFutures.get(i).join();
                assertTrue(result.isSuccess(), "message index " + i + " should be accepted");
                assertEquals(CommandType.CHAT_SEND_ACK, result.getResponseEnvelope().getCommand());
                Map<?, ?> body = (Map<?, ?>) result.getResponseEnvelope().getBody();
                assertEquals("c-burst-" + i, body.get("clientMsgID"));
                assertNotNull(body.get("serverMsgID"));
            }
            assertEquals(0, conn.getInflightSendCount());
        } finally {
            localSend.shutdown();
        }
    }

    private static GatewayMessageSender createGatewayMessageSender(QueueAdapter queueAdapter) {
        return createGatewayMessageSender(queueAdapter, new PostOfficeProperties());
    }

    private static GatewayMessageSender createGatewayMessageSender(
            QueueAdapter queueAdapter,
            PostOfficeProperties properties) {
        GatewayMessageSender service = new GatewayMessageSender(
                queueAdapter,
                properties,
                null,
                null);
        MessageSendPermissionService permissionService = mock(MessageSendPermissionService.class);
        when(permissionService.check(any())).thenReturn(new MessageSendPermissionResult());
        when(permissionService.checkBatch(any())).thenCallRealMethod();
        ReflectionTestUtils.setField(service, "messageSendPermissionService", permissionService);
        return service;
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }

    private static ClientEnvelope envelope(Message message) {
        ClientEnvelope envelope = new ClientEnvelope();
        envelope.setCommand(CommandType.CHAT_SEND);
        envelope.setRequestId("req-" + message.getClientMsgId());
        envelope.setBody(ProtoMessageMapper.toProto(message).toByteArray());
        return envelope;
    }

    private static Message message(String receiverId, String clientMsgId) {
        Message message = new Message();
        message.setClientMsgId(clientMsgId);
        message.setReceiverId(receiverId);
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
        connection.setUserId("user-1");
        connection.setSessionId("session-1");
        connection.setPlatformType(PlatformType.IOS);
        connection.setState(ConnectionState.AUTHENTICATED);
        return connection;
    }
}
