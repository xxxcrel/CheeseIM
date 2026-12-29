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
import org.mockito.ArgumentCaptor;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.postoffice.connection.ConnectionSessionGuard;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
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

        ServerProperties properties = new ServerProperties();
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

        ChatSendMessageHandler handler = new ChatSendMessageHandler(guard, new ServerProperties(), localSend, null, null);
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

        ServerProperties properties = new ServerProperties();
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

        ChatSendMessageHandler handler = new ChatSendMessageHandler(guard, new ServerProperties(), rejectingSender, null, null);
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
    void completionPoolBackpressureShouldRejectBeforeTouchingQueue() {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        ServerProperties properties = new ServerProperties();
        properties.getBusiness().setSendCompletionQueueCapacity(1000);
        GatewayMessageSender localSend = createGatewayMessageSender(queueAdapter, properties);
        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        doNothing().when(guard).ensureSessionActive(any(UserConnection.class));

        ChatSendMessageHandler handler = new ChatSendMessageHandler(guard, properties, localSend, null, null);
        UserConnection conn = connection();
        ThreadPoolExecutor completionPool =
                (ThreadPoolExecutor) ReflectionTestUtils.getField(localSend, "completionExecutor");
        BlockingQueue<Runnable> queue = completionPool.getQueue();
        try {
            // 填充至 90% 高水位（capacity=1000, reserve=100），触发入口反压保护。
            for (int i = 0; i < 900; i++) {
                queue.add(() -> {
                });
            }
            assertTrue(localSend.isCompletionPoolBackpressured());

            MessageHandler.HandleResult rejected =
                    handler.handleAsync(conn, envelope(message("user-2", "c-bp-1"))).join();
            assertFalse(rejected.isSuccess());
            assertFalse(rejected.isShouldClose());
            assertEquals(CommandType.ERROR, rejected.getResponseEnvelope().getCommand());
            assertEquals(
                    ErrorCode.SERVICE_UNAVAILABLE.getCode(),
                    ((Number) ((Map<?, ?>) rejected.getResponseEnvelope().getBody()).get("code")).intValue());
            assertEquals(0, conn.getInflightSendCount());
            verify(queueAdapter, never()).sendAsync(anyString(), anyString(), any(byte[].class));

            // 排空后恢复正常接收。
            queue.clear();
            assertFalse(localSend.isCompletionPoolBackpressured());
        } finally {
            queue.clear();
            localSend.shutdown();
        }
    }

    private static GatewayMessageSender createGatewayMessageSender(QueueAdapter queueAdapter) {
        return createGatewayMessageSender(queueAdapter, new ServerProperties());
    }

    private static GatewayMessageSender createGatewayMessageSender(
            QueueAdapter queueAdapter,
            ServerProperties properties) {
        GatewayMessageSender service = new GatewayMessageSender(
                queueAdapter,
                properties,
                null,
                null);
        MessageSendPermissionService permissionService = mock(MessageSendPermissionService.class);
        when(permissionService.check(any())).thenReturn(new MessageSendPermissionResult());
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
