package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.dto.conversation.ReadAckCommand;
import com.cheeseocean.im.common.api.dto.conversation.ReadSeqUpdate;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ConnectionState;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.proto.ProtoChatReadCommand;
import com.cheeseocean.im.postoffice.config.PostOfficeProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionSessionGuard;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class ChatReadMessageHandlerTest {

    @Test
    void shouldAcknowledgeReadSeqAndReturnTypedReadEnvelope() {
        ReadStateService service = mock(ReadStateService.class);
        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        doNothing().when(guard).ensureSessionActive(any(UserConnection.class));
        ReadSeqUpdate update = new ReadSeqUpdate();
        update.setConversationId("s:user-1:user-2");
        update.setReaderUserId("user-1");
        update.setReadSeq(8L);
        when(service.acknowledge("user-1", "s:user-1:user-2", 10L)).thenReturn(update);

        UserConnection conn = connection();
        MessageHandler.HandleResult result = handler(service, guard).handle(conn, envelope(10L));

        assertTrue(result.isSuccess());
        assertEquals(CommandType.CHAT_READ, result.getResponseEnvelope().getCommand());
        verify(service).acknowledge("user-1", "s:user-1:user-2", 10L);
        assertEquals(0, conn.getInflightStatusCount());
    }

    @ParameterizedTest
    @ValueSource(longs = {0L, -1L, -100L})
    void shouldRejectNonPositiveReadSeqBeforeEnqueuingOrCallingService(long invalidSeq) {
        ReadStateService service = mock(ReadStateService.class);
        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        doNothing().when(guard).ensureSessionActive(any(UserConnection.class));

        PostOfficeProperties properties = new PostOfficeProperties();
        properties.getBusiness().setStatusBatchEnabled(true);
        ChatReadMessageHandler batchHandler = new ChatReadMessageHandler(guard, properties);
        ReflectionTestUtils.setField(batchHandler, "readStateService", service);
        UserConnection conn = connection();

        try {
            MessageHandler.HandleResult result = batchHandler.handle(conn, envelope(invalidSeq));

            assertFalse(result.isSuccess());
            assertFalse(result.isShouldClose());
            assertEquals(
                    ErrorCode.INVALID_PARAM.getCode(),
                    ((Number) ((Map<?, ?>) result.getResponseEnvelope().getBody()).get("code")).intValue());
            verifyNoInteractions(service);
            assertEquals(0, conn.getInflightStatusCount());
        } finally {
            batchHandler.shutdown();
        }
    }

    @Test
    void asyncBatchPathShouldCoalesceReceiptsAndMapNullSlotToInvalidParam() throws Exception {
        ReadStateService service = mock(ReadStateService.class);
        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        doNothing().when(guard).ensureSessionActive(any(UserConnection.class));
        when(service.acknowledgeBatch(anyList())).thenAnswer(invocation -> {
            List<ReadAckCommand> commands = invocation.getArgument(0);
            List<ReadSeqUpdate> updates = new ArrayList<>(commands.size());
            for (ReadAckCommand command : commands) {
                if ("s:denied:conv".equals(command.getConversationId())) {
                    updates.add(null);
                    continue;
                }
                ReadSeqUpdate update = new ReadSeqUpdate();
                update.setConversationId(command.getConversationId());
                update.setReaderUserId(command.getUserId());
                update.setReadSeq(command.getReadSeq());
                updates.add(update);
            }
            return updates;
        });

        PostOfficeProperties properties = new PostOfficeProperties();
        properties.getBusiness().setStatusBatchEnabled(true);
        properties.getBusiness().setStatusBatchSize(16);
        properties.getBusiness().setStatusBatchLingerMs(40L);
        ChatReadMessageHandler batchHandler = new ChatReadMessageHandler(guard, properties);
        ReflectionTestUtils.setField(batchHandler, "readStateService", service);
        UserConnection conn = connection();

        try {
            CompletableFuture<MessageHandler.HandleResult> f1 = batchHandler.handleAsync(
                    conn, envelope("read-1", "s:user-1:user-2", 12L));
            CompletableFuture<MessageHandler.HandleResult> f2 = batchHandler.handleAsync(
                    conn, envelope("read-2", "s:denied:conv", 5L));
            CompletableFuture<MessageHandler.HandleResult> f3 = batchHandler.handleAsync(
                    conn, envelope("read-3", "g:group-1", 40L));

            CompletableFuture.allOf(f1, f2, f3).get(5, TimeUnit.SECONDS);

            verify(service, times(1)).acknowledgeBatch(anyList());

            MessageHandler.HandleResult r1 = f1.join();
            assertTrue(r1.isSuccess());
            assertEquals(12L, ((Map<?, ?>) r1.getResponseEnvelope().getBody()).get("readSeq"));

            MessageHandler.HandleResult r2 = f2.join();
            assertFalse(r2.isSuccess());
            assertFalse(r2.isShouldClose());
            assertEquals(
                    ErrorCode.INVALID_PARAM.getCode(),
                    ((Number) ((Map<?, ?>) r2.getResponseEnvelope().getBody()).get("code")).intValue());

            MessageHandler.HandleResult r3 = f3.join();
            assertTrue(r3.isSuccess());
            assertEquals(40L, ((Map<?, ?>) r3.getResponseEnvelope().getBody()).get("readSeq"));

            assertEquals(0, conn.getInflightStatusCount());
        } finally {
            batchHandler.shutdown();
        }
    }

    @Test
    void shouldRejectWithRateLimitedWhenPerConnectionInflightStatusCapReached() throws Exception {
        CountDownLatch batchEntered = new CountDownLatch(1);
        CountDownLatch releaseBatch = new CountDownLatch(1);
        ReadStateService service = mock(ReadStateService.class);
        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        doNothing().when(guard).ensureSessionActive(any(UserConnection.class));
        when(service.acknowledgeBatch(anyList())).thenAnswer(invocation -> {
            batchEntered.countDown();
            releaseBatch.await(5, TimeUnit.SECONDS);
            List<ReadAckCommand> commands = invocation.getArgument(0);
            List<ReadSeqUpdate> updates = new ArrayList<>(commands.size());
            for (ReadAckCommand command : commands) {
                ReadSeqUpdate update = new ReadSeqUpdate();
                update.setConversationId(command.getConversationId());
                update.setReaderUserId(command.getUserId());
                update.setReadSeq(command.getReadSeq());
                updates.add(update);
            }
            return updates;
        });

        PostOfficeProperties properties = new PostOfficeProperties();
        properties.getBusiness().setStatusBatchEnabled(true);
        properties.getBusiness().setStatusBatchLingerMs(0L);
        properties.getMessageLimits().setMaxInflightStatusPerConn(1);
        ChatReadMessageHandler batchHandler = new ChatReadMessageHandler(guard, properties);
        ReflectionTestUtils.setField(batchHandler, "readStateService", service);
        UserConnection conn = connection();

        try {
            CompletableFuture<MessageHandler.HandleResult> first = batchHandler.handleAsync(
                    conn, envelope("read-1", "s:user-1:user-2", 10L));
            assertTrue(batchEntered.await(3, TimeUnit.SECONDS));
            assertEquals(1, conn.getInflightStatusCount());

            CompletableFuture<MessageHandler.HandleResult> second = batchHandler.handleAsync(
                    conn, envelope("read-2", "s:user-1:user-2", 11L));
            assertTrue(second.isDone());
            MessageHandler.HandleResult rejected = second.join();
            assertFalse(rejected.isSuccess());
            assertFalse(rejected.isShouldClose());
            assertEquals(
                    ErrorCode.RATE_LIMITED.getCode(),
                    ((Number) ((Map<?, ?>) rejected.getResponseEnvelope().getBody()).get("code")).intValue());

            releaseBatch.countDown();
            assertTrue(first.get(5, TimeUnit.SECONDS).isSuccess());
            assertEquals(0, conn.getInflightStatusCount());
        } finally {
            releaseBatch.countDown();
            batchHandler.shutdown();
        }
    }

    @Test
    void batchRpcFailureShouldReturnServiceUnavailableWithoutClosingAndReleaseInflight() throws Exception {
        ReadStateService service = mock(ReadStateService.class);
        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        doNothing().when(guard).ensureSessionActive(any(UserConnection.class));
        when(service.acknowledgeBatch(anyList())).thenThrow(new RuntimeException("dubbo timeout"));

        PostOfficeProperties properties = new PostOfficeProperties();
        properties.getBusiness().setStatusBatchEnabled(true);
        properties.getBusiness().setStatusBatchLingerMs(0L);
        ChatReadMessageHandler batchHandler = new ChatReadMessageHandler(guard, properties);
        ReflectionTestUtils.setField(batchHandler, "readStateService", service);
        UserConnection conn = connection();

        try {
            MessageHandler.HandleResult result = batchHandler.handleAsync(
                    conn, envelope("read-fail", "s:user-1:user-2", 10L)).get(5, TimeUnit.SECONDS);

            assertFalse(result.isSuccess());
            assertFalse(result.isShouldClose());
            assertEquals(
                    ErrorCode.SERVICE_UNAVAILABLE.getCode(),
                    ((Number) ((Map<?, ?>) result.getResponseEnvelope().getBody()).get("code")).intValue());
            assertEquals(0, conn.getInflightStatusCount());
        } finally {
            batchHandler.shutdown();
        }
    }

    @Test
    void statusBatchDisabledShouldUseDirectAcknowledgePath() {
        ReadStateService service = mock(ReadStateService.class);
        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        doNothing().when(guard).ensureSessionActive(any(UserConnection.class));
        ReadSeqUpdate update = new ReadSeqUpdate();
        update.setConversationId("s:user-1:user-2");
        update.setReaderUserId("user-1");
        update.setReadSeq(10L);
        when(service.acknowledge("user-1", "s:user-1:user-2", 10L)).thenReturn(update);

        PostOfficeProperties properties = new PostOfficeProperties();
        properties.getBusiness().setStatusBatchEnabled(false);
        ChatReadMessageHandler directHandler = new ChatReadMessageHandler(guard, properties);
        ReflectionTestUtils.setField(directHandler, "readStateService", service);
        UserConnection conn = connection();

        MessageHandler.HandleResult result = directHandler.handle(conn, envelope(10L));

        assertTrue(result.isSuccess());
        verify(service, times(1)).acknowledge("user-1", "s:user-1:user-2", 10L);
        verify(service, never()).acknowledgeBatch(anyList());
        assertEquals(0, conn.getInflightStatusCount());
    }

    private static ChatReadMessageHandler handler(ReadStateService service, ConnectionSessionGuard guard) {
        ChatReadMessageHandler handler = new ChatReadMessageHandler(guard);
        ReflectionTestUtils.setField(handler, "readStateService", service);
        return handler;
    }

    private static ClientEnvelope envelope(long readSeq) {
        return envelope("read-1", "s:user-1:user-2", readSeq);
    }

    private static ClientEnvelope envelope(String requestId, String conversationId, long readSeq) {
        ClientEnvelope envelope = new ClientEnvelope();
        envelope.setCommand(CommandType.CHAT_READ);
        envelope.setRequestId(requestId);
        envelope.setBody(ProtoChatReadCommand.newBuilder()
                .setConversationId(conversationId).setReadSeq(readSeq).build().toByteArray());
        return envelope;
    }

    private static UserConnection connection() {
        UserConnection connection = new UserConnection();
        connection.setConnectionId("conn-1");
        connection.setUserId("user-1");
        connection.markAuthenticated();
        connection.setUserId("user-1");
        connection.setState(ConnectionState.AUTHENTICATED);
        return connection;
    }
}
