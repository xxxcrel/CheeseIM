package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.dto.message.MessageMutationResult;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ConnectionState;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.message.MessageMutationService;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.proto.ProtoChatRevokeCommand;
import com.cheeseocean.im.postoffice.connection.ConnectionSessionGuard;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class ChatRevokeMessageHandlerTest {

    @Test
    void shouldRevokeThroughSharedServiceAndReturnTypedEnvelope() {
        MessageMutationService service = mock(MessageMutationService.class);
        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        doNothing().when(guard).ensureSessionActive(any(UserConnection.class));
        MessageMutationResult mutation = new MessageMutationResult();
        mutation.setSuccess(true);
        mutation.setConversationId("s:user-1:user-2");
        mutation.setServerMsgId("server-1");
        mutation.setOperatorUserId("user-1");
        mutation.setTargetSenderId("user-1");
        when(service.revoke("user-1", "s:user-1:user-2", "server-1", "误发"))
                .thenReturn(mutation);

        MessageHandler.HandleResult result = handler(service, guard).handle(connection(), envelope());

        assertTrue(result.isSuccess());
        assertEquals(CommandType.CHAT_REVOKE, result.getResponseEnvelope().getCommand());
        verify(service).revoke("user-1", "s:user-1:user-2", "server-1", "误发");
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldPreserveNumericBusinessErrorCodeOnRevokeRejection() {
        MessageMutationService service = mock(MessageMutationService.class);
        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        doNothing().when(guard).ensureSessionActive(any(UserConnection.class));
        when(service.revoke("user-1", "s:user-1:user-2", "server-1", "误发"))
                .thenReturn(MessageMutationResult.rejected(ErrorCode.MESSAGE_REVOKE_WINDOW_EXPIRED))
                .thenReturn(null);

        ChatRevokeMessageHandler revokeHandler = handler(service, guard);

        MessageHandler.HandleResult expired = revokeHandler.handle(connection(), envelope());
        assertEquals(CommandType.ERROR, expired.getResponseEnvelope().getCommand());
        Map<String, Object> expiredBody = (Map<String, Object>) expired.getResponseEnvelope().getBody();
        assertEquals(ErrorCode.MESSAGE_REVOKE_WINDOW_EXPIRED.getCode(), expiredBody.get("code"));

        MessageHandler.HandleResult nullResp = revokeHandler.handle(connection(), envelope());
        assertEquals(CommandType.ERROR, nullResp.getResponseEnvelope().getCommand());
        Map<String, Object> nullBody = (Map<String, Object>) nullResp.getResponseEnvelope().getBody();
        assertEquals(ErrorCode.INTERNAL_ERROR.getCode(), nullBody.get("code"));
    }

    private static ChatRevokeMessageHandler handler(MessageMutationService service, ConnectionSessionGuard guard) {
        ChatRevokeMessageHandler handler = new ChatRevokeMessageHandler(guard);
        ReflectionTestUtils.setField(handler, "messageMutationService", service);
        return handler;
    }

    private static ClientEnvelope envelope() {
        ClientEnvelope envelope = new ClientEnvelope();
        envelope.setCommand(CommandType.CHAT_REVOKE);
        envelope.setRequestId("revoke-1");
        envelope.setBody(ProtoChatRevokeCommand.newBuilder()
                .setConversationId("s:user-1:user-2").setServerMsgId("server-1").setReason("误发")
                .build().toByteArray());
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
