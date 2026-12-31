package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.conversation.DeliveryStateService;
import com.cheeseocean.im.common.api.dto.conversation.DeliveryAckCommand;
import com.cheeseocean.im.common.api.dto.conversation.DeliverySeqUpdate;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.proto.ProtoChatDeliveryAckCommand;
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
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class ChatDeliveryMessageHandlerTest {

    @Test
    void shouldAcceptAuthenticatedDeviceHighWatermark() {
        DeliveryStateService service = mock(DeliveryStateService.class);
        DeliverySeqUpdate update = new DeliverySeqUpdate();
        update.setConversationId("s:u1:u2");
        update.setRecipientUserId("u2");
        update.setDeviceId("ios-1");
        update.setDeliveredSeq(9L);
        when(service.acknowledge("u2", "ios-1", "s:u1:u2", 9L, "op-1")).thenReturn(update);
        ChatDeliveryMessageHandler handler = new ChatDeliveryMessageHandler(mock(ConnectionSessionGuard.class));
        ReflectionTestUtils.setField(handler, "deliveryStateService", service);
        UserConnection connection = connection("u2", "ios-1");
        ClientEnvelope envelope = envelope("op-1", "s:u1:u2", "ios-1", 9L, "op-1");

        MessageHandler.HandleResult result = handler.handle(connection, envelope);

        assertTrue(result.isSuccess());
        assertEquals(CommandType.CHAT_DELIVERY, result.getResponseEnvelope().getCommand());
        assertEquals(0, connection.getInflightStatusCount());
    }

    @ParameterizedTest
    @ValueSource(strings = {"g:crew", "n:u2", "ng:club", "s:other1:other2", "s:u2:u1", "s:u2:", "s::u2"})
    void shouldRejectNonPrivateForgedOrNonCanonicalConversationWithoutCallingDeliveryStateService(
            String conversationId) {
        DeliveryStateService service = mock(DeliveryStateService.class);
        ChatDeliveryMessageHandler handler = new ChatDeliveryMessageHandler(mock(ConnectionSessionGuard.class));
        ReflectionTestUtils.setField(handler, "deliveryStateService", service);

        UserConnection connection = connection("u2", "ios-1");
        ClientEnvelope envelope = envelope("req-invalid-conv", conversationId, "ios-1", 9L, "op-1");

        MessageHandler.HandleResult result = handler.handle(connection, envelope);

        assertFalse(result.isSuccess());
        assertFalse(result.isShouldClose());
        assertEquals(CommandType.ERROR, result.getResponseEnvelope().getCommand());
        assertEquals(
                ErrorCode.INVALID_PARAM.getCode(),
                ((Number) ((Map<?, ?>) result.getResponseEnvelope().getBody()).get("code")).intValue());
        verifyNoInteractions(service);
    }

    @Test
    void asyncBatchPathShouldCoalesceMultiDeviceReceiptsAndMapNullSlotToInvalidParam() throws Exception {
        DeliveryStateService service = mock(DeliveryStateService.class);
        when(service.acknowledgeBatch(anyList())).thenAnswer(invocation -> {
            List<DeliveryAckCommand> commands = invocation.getArgument(0);
            List<DeliverySeqUpdate> updates = new ArrayList<>(commands.size());
            for (DeliveryAckCommand command : commands) {
                if ("op-reject".equals(command.getOpId())) {
                    updates.add(null);
                    continue;
                }
                DeliverySeqUpdate update = new DeliverySeqUpdate();
                update.setConversationId(command.getConversationId());
                update.setRecipientUserId(command.getUserId());
                update.setDeviceId(command.getDeviceId());
                update.setDeliveredSeq(command.getMaxDeliveredSeq());
                updates.add(update);
            }
            return updates;
        });

        PostOfficeProperties properties = new PostOfficeProperties();
        properties.getBusiness().setStatusBatchEnabled(true);
        properties.getBusiness().setStatusBatchSize(16);
        properties.getBusiness().setStatusBatchLingerMs(40L);
        ChatDeliveryMessageHandler handler = new ChatDeliveryMessageHandler(
                mock(ConnectionSessionGuard.class), properties);
        ReflectionTestUtils.setField(handler, "deliveryStateService", service);

        UserConnection iosConn = connection("u2", "ios-1");
        UserConnection androidConn = connection("u2", "android-1");

        try {
            CompletableFuture<MessageHandler.HandleResult> f1 = handler.handleAsync(
                    iosConn, envelope("req-1", "s:u1:u2", "ios-1", 11L, "op-1"));
            CompletableFuture<MessageHandler.HandleResult> f2 = handler.handleAsync(
                    androidConn, envelope("req-2", "s:u1:u2", "android-1", 22L, "op-2"));
            CompletableFuture<MessageHandler.HandleResult> f3 = handler.handleAsync(
                    iosConn, envelope("req-3", "s:u1:u2", "ios-1", 33L, "op-reject"));

            CompletableFuture.allOf(f1, f2, f3).get(5, TimeUnit.SECONDS);

            verify(service, times(1)).acknowledgeBatch(anyList());

            MessageHandler.HandleResult r1 = f1.join();
            assertTrue(r1.isSuccess());
            Map<?, ?> body1 = (Map<?, ?>) r1.getResponseEnvelope().getBody();
            assertEquals("ios-1", body1.get("deviceId"));
            assertEquals(11L, body1.get("deliveredSeq"));

            MessageHandler.HandleResult r2 = f2.join();
            assertTrue(r2.isSuccess());
            Map<?, ?> body2 = (Map<?, ?>) r2.getResponseEnvelope().getBody();
            assertEquals("android-1", body2.get("deviceId"));
            assertEquals(22L, body2.get("deliveredSeq"));

            MessageHandler.HandleResult r3 = f3.join();
            assertFalse(r3.isSuccess());
            assertFalse(r3.isShouldClose());
            assertEquals(
                    ErrorCode.INVALID_PARAM.getCode(),
                    ((Number) ((Map<?, ?>) r3.getResponseEnvelope().getBody()).get("code")).intValue());

            assertEquals(0, iosConn.getInflightStatusCount());
            assertEquals(0, androidConn.getInflightStatusCount());
        } finally {
            handler.shutdown();
        }
    }

    @Test
    void shouldRejectWithRateLimitedWhenPerConnectionInflightStatusCapReached() throws Exception {
        CountDownLatch batchEntered = new CountDownLatch(1);
        CountDownLatch releaseBatch = new CountDownLatch(1);
        DeliveryStateService service = mock(DeliveryStateService.class);
        when(service.acknowledgeBatch(anyList())).thenAnswer(invocation -> {
            batchEntered.countDown();
            releaseBatch.await(5, TimeUnit.SECONDS);
            List<DeliveryAckCommand> commands = invocation.getArgument(0);
            List<DeliverySeqUpdate> updates = new ArrayList<>(commands.size());
            for (DeliveryAckCommand command : commands) {
                DeliverySeqUpdate update = new DeliverySeqUpdate();
                update.setConversationId(command.getConversationId());
                update.setRecipientUserId(command.getUserId());
                update.setDeviceId(command.getDeviceId());
                update.setDeliveredSeq(command.getMaxDeliveredSeq());
                updates.add(update);
            }
            return updates;
        });

        PostOfficeProperties properties = new PostOfficeProperties();
        properties.getBusiness().setStatusBatchEnabled(true);
        properties.getBusiness().setStatusBatchLingerMs(0L);
        properties.getMessageLimits().setMaxInflightStatusPerConn(1);
        ChatDeliveryMessageHandler handler = new ChatDeliveryMessageHandler(
                mock(ConnectionSessionGuard.class), properties);
        ReflectionTestUtils.setField(handler, "deliveryStateService", service);
        UserConnection conn = connection("u2", "ios-1");

        try {
            CompletableFuture<MessageHandler.HandleResult> first = handler.handleAsync(
                    conn, envelope("req-1", "s:u1:u2", "ios-1", 5L, "op-1"));
            assertTrue(batchEntered.await(3, TimeUnit.SECONDS));
            assertEquals(1, conn.getInflightStatusCount());

            CompletableFuture<MessageHandler.HandleResult> second = handler.handleAsync(
                    conn, envelope("req-2", "s:u1:u2", "ios-1", 6L, "op-2"));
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
            handler.shutdown();
        }
    }

    @Test
    void batchRpcFailureShouldReturnServiceUnavailableWithoutClosingAndReleaseInflight() throws Exception {
        DeliveryStateService service = mock(DeliveryStateService.class);
        when(service.acknowledgeBatch(anyList())).thenThrow(new RuntimeException("dubbo timeout"));

        PostOfficeProperties properties = new PostOfficeProperties();
        properties.getBusiness().setStatusBatchEnabled(true);
        properties.getBusiness().setStatusBatchLingerMs(0L);
        ChatDeliveryMessageHandler handler = new ChatDeliveryMessageHandler(
                mock(ConnectionSessionGuard.class), properties);
        ReflectionTestUtils.setField(handler, "deliveryStateService", service);
        UserConnection conn = connection("u2", "ios-1");

        try {
            MessageHandler.HandleResult result = handler.handleAsync(
                    conn, envelope("req-fail", "s:u1:u2", "ios-1", 9L, "op-fail")).get(5, TimeUnit.SECONDS);

            assertFalse(result.isSuccess());
            assertFalse(result.isShouldClose());
            assertEquals(
                    ErrorCode.SERVICE_UNAVAILABLE.getCode(),
                    ((Number) ((Map<?, ?>) result.getResponseEnvelope().getBody()).get("code")).intValue());
            assertEquals(0, conn.getInflightStatusCount());
        } finally {
            handler.shutdown();
        }
    }

    @Test
    void statusBatchDisabledShouldUseDirectAcknowledgePath() {
        DeliveryStateService service = mock(DeliveryStateService.class);
        DeliverySeqUpdate update = new DeliverySeqUpdate();
        update.setConversationId("s:u1:u2");
        update.setRecipientUserId("u2");
        update.setDeviceId("ios-1");
        update.setDeliveredSeq(9L);
        when(service.acknowledge("u2", "ios-1", "s:u1:u2", 9L, "op-1")).thenReturn(update);

        PostOfficeProperties properties = new PostOfficeProperties();
        properties.getBusiness().setStatusBatchEnabled(false);
        ChatDeliveryMessageHandler handler = new ChatDeliveryMessageHandler(
                mock(ConnectionSessionGuard.class), properties);
        ReflectionTestUtils.setField(handler, "deliveryStateService", service);
        UserConnection conn = connection("u2", "ios-1");

        MessageHandler.HandleResult result = handler.handle(
                conn, envelope("req-direct", "s:u1:u2", "ios-1", 9L, "op-1"));

        assertTrue(result.isSuccess());
        verify(service, times(1)).acknowledge("u2", "ios-1", "s:u1:u2", 9L, "op-1");
        verify(service, never()).acknowledgeBatch(anyList());
        assertEquals(0, conn.getInflightStatusCount());
    }

    private static UserConnection connection(String userId, String deviceId) {
        UserConnection connection = new UserConnection();
        connection.setConnectionId("conn-" + userId + "-" + deviceId);
        connection.setUserId(userId);
        connection.setDeviceId(deviceId);
        connection.markAuthenticated();
        return connection;
    }

    private static ClientEnvelope envelope(
            String requestId,
            String conversationId,
            String deviceId,
            long maxDeliveredSeq,
            String opId) {
        ClientEnvelope envelope = new ClientEnvelope();
        envelope.setCommand(CommandType.CHAT_DELIVERY);
        envelope.setRequestId(requestId);
        envelope.setBody(ProtoChatDeliveryAckCommand.newBuilder()
                .setConversationId(conversationId)
                .setMaxDeliveredSeq(maxDeliveredSeq)
                .setDeviceId(deviceId)
                .setOpId(opId)
                .build()
                .toByteArray());
        return envelope;
    }
}
