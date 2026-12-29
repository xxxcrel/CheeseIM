package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.conversation.DeliveryStateService;
import com.cheeseocean.im.common.api.dto.conversation.DeliverySeqUpdate;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.proto.ProtoChatDeliveryAckCommand;
import com.cheeseocean.im.postoffice.connection.ConnectionSessionGuard;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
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
        update.setConversationId("s:u1:u2"); update.setRecipientUserId("u2");
        update.setDeviceId("ios-1"); update.setDeliveredSeq(9L);
        when(service.acknowledge("u2", "ios-1", "s:u1:u2", 9L, "op-1")).thenReturn(update);
        ChatDeliveryMessageHandler handler = new ChatDeliveryMessageHandler(mock(ConnectionSessionGuard.class));
        ReflectionTestUtils.setField(handler, "deliveryStateService", service);
        UserConnection connection = new UserConnection(); connection.setUserId("u2"); connection.setDeviceId("ios-1");
        connection.markAuthenticated();
        ClientEnvelope envelope = new ClientEnvelope(); envelope.setCommand(CommandType.CHAT_DELIVERY); envelope.setRequestId("op-1");
        envelope.setBody(ProtoChatDeliveryAckCommand.newBuilder().setConversationId("s:u1:u2")
                .setMaxDeliveredSeq(9L).setDeviceId("ios-1").setOpId("op-1").build().toByteArray());

        MessageHandler.HandleResult result = handler.handle(connection, envelope);

        assertTrue(result.isSuccess());
        assertEquals(CommandType.CHAT_DELIVERY, result.getResponseEnvelope().getCommand());
    }

    @ParameterizedTest
    @ValueSource(strings = {"g:crew", "n:u2", "ng:club", "s:other1:other2", "s:u2:u1", "s:u2:", "s::u2"})
    void shouldRejectNonPrivateForgedOrNonCanonicalConversationWithoutCallingDeliveryStateService(
            String conversationId) {
        DeliveryStateService service = mock(DeliveryStateService.class);
        ChatDeliveryMessageHandler handler = new ChatDeliveryMessageHandler(mock(ConnectionSessionGuard.class));
        ReflectionTestUtils.setField(handler, "deliveryStateService", service);

        UserConnection connection = new UserConnection();
        connection.setUserId("u2");
        connection.setDeviceId("ios-1");
        connection.markAuthenticated();

        ClientEnvelope envelope = new ClientEnvelope();
        envelope.setCommand(CommandType.CHAT_DELIVERY);
        envelope.setRequestId("req-invalid-conv");
        envelope.setBody(ProtoChatDeliveryAckCommand.newBuilder()
                .setConversationId(conversationId)
                .setMaxDeliveredSeq(9L)
                .setDeviceId("ios-1")
                .setOpId("op-1")
                .build()
                .toByteArray());

        MessageHandler.HandleResult result = handler.handle(connection, envelope);

        assertFalse(result.isSuccess());
        assertFalse(result.isShouldClose());
        assertEquals(CommandType.ERROR, result.getResponseEnvelope().getCommand());
        assertEquals(
                ErrorCode.INVALID_PARAM.getCode(),
                ((Number) ((Map<?, ?>) result.getResponseEnvelope().getBody()).get("code")).intValue());
        verifyNoInteractions(service);
    }
}
