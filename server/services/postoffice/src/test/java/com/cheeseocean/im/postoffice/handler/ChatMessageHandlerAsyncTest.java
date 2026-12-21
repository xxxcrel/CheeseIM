package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ConnectionState;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionResult;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionService;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ProtoMessageMapper;
import com.cheeseocean.im.common.api.protocol.QueueMessageMapper;
import org.mockito.ArgumentCaptor;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.store.idempotency.message.MessageSendInboxStore;
import com.cheeseocean.im.postoffice.auth.ConnectionSessionGuard;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionContext;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.cheeseocean.im.postoffice.send.LocalMessageSendService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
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

        MessageSendInboxStore inboxStore = mockInboxStore();
        LocalMessageSendService localSend = createLocalSendService(queueAdapter, inboxStore);
        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        doNothing().when(guard).ensureSessionActive(any(UserConnection.class));

        ServerProperties properties = new ServerProperties();
        ChatMessageHandler handler = new ChatMessageHandler(guard, properties, provider(localSend), null, null);
        UserConnection conn = connection();

        Message clientMessage = message("user-2", "c-1");
        ClientEnvelope envelope = envelope(clientMessage);
        envelope.setGatewayRecvAtMs(1234L);

        try {
            CompletableFuture<MessageHandler.HandleResult> future = handler.handleAsync(conn, envelope);
            ArgumentCaptor<byte[]> payload = ArgumentCaptor.forClass(byte[].class);
            verify(queueAdapter, timeout(1000)).sendAsync(anyString(), anyString(), payload.capture());
            assertEquals(1234L, QueueMessageMapper.parse(payload.getValue()).getGatewayRecvAtMs());

            assertFalse(future.isDone());
            assertEquals(1, conn.getInflightSendCount());
            verify(inboxStore, never()).markAccepted(anyString(), anyString(), anyString(), anyLong());

            brokerAck.complete(null);
            MessageHandler.HandleResult result = future.join();

            assertTrue(result.isSuccess());
            assertEquals(CommandType.CHAT_SEND_ACK, result.getResponseEnvelope().getCommand());
            assertEquals(0, conn.getInflightSendCount());
            verify(inboxStore).markAccepted(anyString(), anyString(), anyString(), anyLong());
        } finally {
            localSend.shutdown();
        }
    }

    @Test
    void asyncSendFailureShouldReleaseInboxAndInflightWithoutClosingConnection() {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        CompletableFuture<Void> brokerAck = new CompletableFuture<>();
        when(queueAdapter.sendAsync(anyString(), anyString(), any(byte[].class))).thenReturn(brokerAck);

        MessageSendInboxStore inboxStore = mockInboxStore();
        LocalMessageSendService localSend = createLocalSendService(queueAdapter, inboxStore);
        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        doNothing().when(guard).ensureSessionActive(any(UserConnection.class));

        ChatMessageHandler handler = new ChatMessageHandler(guard, new ServerProperties(), provider(localSend), null, null);
        UserConnection conn = connection();

        try {
            CompletableFuture<MessageHandler.HandleResult> future = handler.handleAsync(conn, envelope(message("user-2", "c-2")));
            brokerAck.completeExceptionally(new IllegalStateException("broker timeout"));

            MessageHandler.HandleResult result = future.join();
            assertFalse(result.isSuccess());
            assertFalse(result.isShouldClose());
            assertEquals(CommandType.ERROR, result.getResponseEnvelope().getCommand());
            assertEquals(0, conn.getInflightSendCount());
            verify(inboxStore).release(anyString(), anyString());
        } finally {
            localSend.shutdown();
        }
    }

    @Test
    void shouldRejectWith429WhenPerConnectionInflightLimitReached() {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        CompletableFuture<Void> firstAck = new CompletableFuture<>();
        when(queueAdapter.sendAsync(anyString(), anyString(), any(byte[].class))).thenReturn(firstAck);

        MessageSendInboxStore inboxStore = mockInboxStore();
        LocalMessageSendService localSend = createLocalSendService(queueAdapter, inboxStore);
        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        doNothing().when(guard).ensureSessionActive(any(UserConnection.class));

        ServerProperties properties = new ServerProperties();
        properties.getMessageLimits().setMaxInflightSendsPerConn(1);
        ChatMessageHandler handler = new ChatMessageHandler(guard, properties, provider(localSend), null, null);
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

    private static MessageSendInboxStore mockInboxStore() {
        MessageSendInboxStore store = mock(MessageSendInboxStore.class);
        when(store.claim(anyString(), anyString(), anyString(), anyString(), anyLong()))
                .thenReturn(new MessageSendInboxStore.Claim(
                        MessageSendInboxStore.ClaimStatus.ACQUIRED,
                        "srv-1",
                        1000L,
                        0L,
                        null));
        when(store.bindEffectiveOfflinePush(anyString(), anyString(), anyBoolean())).thenReturn(true);
        when(store.markAccepted(anyString(), anyString(), anyString(), anyLong())).thenReturn(new MessageSendInboxStore.Acceptance(2000L, true));
        return store;
    }

    private static LocalMessageSendService createLocalSendService(
            QueueAdapter queueAdapter,
            MessageSendInboxStore inboxStore) {
        LocalMessageSendService service = new LocalMessageSendService(
                queueAdapter,
                inboxStore,
                null,
                new ServerProperties(),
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
        connection.setConnectionID("conn-1");
        connection.setUserID("user-1");
        connection.setAuthenticated("token");
        ConnectionContext context = new ConnectionContext();
        context.setConnId("conn-1");
        context.setUserId("user-1");
        context.setSessionId("session-1");
        context.setPlatformCode(PlatformType.IOS);
        context.setState(ConnectionState.AUTHENTICATED);
        connection.setContext(context);
        return connection;
    }
}
