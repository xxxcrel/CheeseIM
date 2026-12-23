package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SendMessageResp;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ConnectionState;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ProtoMessageMapper;
import com.cheeseocean.im.postoffice.auth.ConnectionSessionGuard;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.cheeseocean.im.postoffice.send.LocalMessageSendService;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class ChatMessageHandlerTest {

    @Test
    void normalChatSendShouldReturnChatSendEnvelope() {
        LocalMessageSendService sendService = mock(LocalMessageSendService.class);
        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        doNothing().when(guard).ensureSessionActive(any(UserConnection.class));
        SendMessageResp response = new SendMessageResp();
        response.setAccepted(true);
        response.setServerMsgId("server-1");
        when(sendService.sendMessageAsync(any())).thenReturn(CompletableFuture.completedFuture(response));

        MessageHandler.HandleResult result = handler(sendService, guard).handle(connection(), envelope(message("user-2")));

        assertTrue(result.isSuccess());
        assertEquals(CommandType.CHAT_SEND_ACK, result.getResponseEnvelope().getCommand());
        verify(sendService).sendMessageAsync(any());
    }

    @Test
    void invalidPrivateMessageShouldReturnErrorWithoutSending() {
        LocalMessageSendService sendService = mock(LocalMessageSendService.class);
        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        doNothing().when(guard).ensureSessionActive(any(UserConnection.class));

        MessageHandler.HandleResult result = handler(sendService, guard).handle(connection(), envelope(message("")));

        assertFalse(result.isSuccess());
        assertEquals(CommandType.ERROR, result.getResponseEnvelope().getCommand());
        verifyNoInteractions(sendService);
    }

    @Test
    void nonSendableContentTypeShouldBeRejectedWithoutSending() {
        LocalMessageSendService sendService = mock(LocalMessageSendService.class);
        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        Message message = message("user-2");
        message.setContentType(ContentType.SYSTEM_NOTIFY);

        MessageHandler.HandleResult result = handler(sendService, guard).handle(connection(), envelope(message));

        assertFalse(result.isSuccess());
        verifyNoInteractions(sendService);
    }

    @Test
    void oversizedTextContentShouldBeRejectedWithoutSending() {
        LocalMessageSendService sendService = mock(LocalMessageSendService.class);
        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        ServerProperties properties = properties();
        properties.getMessageLimits().setMaxTextBytes(4);

        MessageHandler.HandleResult result = handler(sendService, guard, properties)
                .handle(connection(), envelope(message("user-2")));

        assertFalse(result.isSuccess());
        verifyNoInteractions(sendService);
    }

    @Test
    void oversizedEnvelopeBodyShouldBeRejectedBeforeProtobufParsing() {
        LocalMessageSendService sendService = mock(LocalMessageSendService.class);
        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        ServerProperties properties = properties();
        properties.getMessageLimits().setMaxEnvelopeBodyBytes(1);

        MessageHandler.HandleResult result = handler(sendService, guard, properties)
                .handle(connection(), envelope(message("user-2")));

        assertFalse(result.isSuccess());
        verifyNoInteractions(sendService);
    }

    @Test
    @SuppressWarnings("unchecked")
    void nullOrZeroCodeRejectionFromSendServiceShouldMapToInternalErrorNot1004() {
        LocalMessageSendService sendService = mock(LocalMessageSendService.class);
        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        doNothing().when(guard).ensureSessionActive(any(UserConnection.class));

        SendMessageResp zeroRejected = new SendMessageResp();
        zeroRejected.setAccepted(false);
        zeroRejected.setErrorCode(0);
        when(sendService.sendMessageAsync(any()))
                .thenReturn(CompletableFuture.completedFuture(null))
                .thenReturn(CompletableFuture.completedFuture(zeroRejected));

        ChatSendMessageHandler chatHandler = handler(sendService, guard);

        MessageHandler.HandleResult nullResult = chatHandler.handle(connection(), envelope(message("user-2")));
        assertFalse(nullResult.isSuccess());
        Map<String, Object> nullBody = (Map<String, Object>) nullResult.getResponseEnvelope().getBody();
        assertEquals(ErrorCode.INTERNAL_ERROR.getCode(), nullBody.get("code"));

        MessageHandler.HandleResult zeroResult = chatHandler.handle(connection(), envelope(message("user-2")));
        assertFalse(zeroResult.isSuccess());
        Map<String, Object> zeroBody = (Map<String, Object>) zeroResult.getResponseEnvelope().getBody();
        assertEquals(ErrorCode.INTERNAL_ERROR.getCode(), zeroBody.get("code"));
    }

    private static ChatSendMessageHandler handler(LocalMessageSendService sendService, ConnectionSessionGuard guard) {
        return handler(sendService, guard, properties());
    }

    private static ChatSendMessageHandler handler(
            LocalMessageSendService sendService, ConnectionSessionGuard guard,
            ServerProperties properties) {
        return new ChatSendMessageHandler(guard, properties, sendService, null, null);
    }

    private static ServerProperties properties() {
        return new ServerProperties();
    }

    private static ClientEnvelope envelope(Message message) {
        ClientEnvelope envelope = new ClientEnvelope();
        envelope.setCommand(CommandType.CHAT_SEND);
        envelope.setRequestId("chat-1");
        envelope.setBody(ProtoMessageMapper.toProto(message).toByteArray());
        return envelope;
    }

    private static Message message(String receiverId) {
        Message message = new Message();
        message.setClientMsgId("client-1");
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
        connection.setUserID("user-1");
        connection.setSessionId("session-1");
        connection.setPlatformType(PlatformType.IOS);
        connection.setState(ConnectionState.AUTHENTICATED);
        return connection;
    }
}
