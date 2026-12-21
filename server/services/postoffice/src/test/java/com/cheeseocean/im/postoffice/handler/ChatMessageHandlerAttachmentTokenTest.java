package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SendMessageReq;
import com.cheeseocean.im.common.api.dto.message.SendMessageResp;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ConnectionState;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ProtoMessageMapper;
import com.cheeseocean.im.common.core.objectstorage.token.AttachmentTokenProperties;
import com.cheeseocean.im.common.core.objectstorage.token.AttachmentTokenSigner;
import com.cheeseocean.im.postoffice.auth.ConnectionSessionGuard;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionContext;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.cheeseocean.im.postoffice.send.LocalMessageSendService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ChatMessageHandlerAttachmentTokenTest {

    private static final String SECRET = "cheeseim-postoffice-attachment-token-secret-32b!";

    @Test
    void validAttachmentTokenShouldBeAcceptedAndStrippedBeforeIngress() {
        AttachmentTokenSigner signer = signer();
        LocalMessageSendService sendService = mock(LocalMessageSendService.class);
        SendMessageResp resp = new SendMessageResp();
        resp.setAccepted(true);
        resp.setServerMsgId("srv-img-1");
        when(sendService.sendMessageAsync(any())).thenReturn(CompletableFuture.completedFuture(resp));

        ChatMessageHandler handler = handler(sendService, signer);
        String token = signer.issue("med_img_1", "user-1", "default", ContentType.IMAGE);

        Message msg = attachmentMessage(ContentType.IMAGE, "{\"attachmentId\":\"med_img_1\",\"mimeType\":\"image/png\"}",
                Map.of(ChatMessageHandler.ATTR_ATTACHMENT_TOKEN, token, "keep", "yes"));

        MessageHandler.HandleResult result = handler.handle(connection("user-1"), envelope(msg));

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getResponseEnvelope().getCommand()).isEqualTo(CommandType.CHAT_SEND_ACK);

        ArgumentCaptor<SendMessageReq> captor = ArgumentCaptor.forClass(SendMessageReq.class);
        verify(sendService).sendMessageAsync(captor.capture());
        assertThat(captor.getValue().getMsg().getAttributes())
                .doesNotContainKey(ChatMessageHandler.ATTR_ATTACHMENT_TOKEN)
                .containsEntry("keep", "yes");
    }

    @Test
    void missingOrMismatchedAttachmentTokenShouldBeRejectedWithZeroRpc() {
        AttachmentTokenSigner signer = signer();
        LocalMessageSendService sendService = mock(LocalMessageSendService.class);
        ChatMessageHandler handler = handler(sendService, signer);

        // 1. 缺失 token
        Message missingToken = attachmentMessage(ContentType.IMAGE, "{\"attachmentId\":\"med_1\"}", Map.of());
        assertThat(handler.handle(connection("user-1"), envelope(missingToken)).isSuccess()).isFalse();

        // 2. 其他用户签发的 token（越权引用）
        String otherUsersToken = signer.issue("med_1", "user-2", "default", ContentType.IMAGE);
        Message stolenToken = attachmentMessage(ContentType.IMAGE, "{\"attachmentId\":\"med_1\"}",
                Map.of(ChatMessageHandler.ATTR_ATTACHMENT_TOKEN, otherUsersToken));
        assertThat(handler.handle(connection("user-1"), envelope(stolenToken)).isSuccess()).isFalse();

        // 3. mediaId 不匹配
        String wrongMediaToken = signer.issue("med_other", "user-1", "default", ContentType.IMAGE);
        Message mismatchedMedia = attachmentMessage(ContentType.IMAGE, "{\"attachmentId\":\"med_1\"}",
                Map.of(ChatMessageHandler.ATTR_ATTACHMENT_TOKEN, wrongMediaToken));
        assertThat(handler.handle(connection("user-1"), envelope(mismatchedMedia)).isSuccess()).isFalse();

        // 4. ContentType 不匹配（把 FILE 令牌当 IMAGE 发送）
        String wrongTypeToken = signer.issue("med_1", "user-1", "default", ContentType.FILE);
        Message mismatchedType = attachmentMessage(ContentType.IMAGE, "{\"attachmentId\":\"med_1\"}",
                Map.of(ChatMessageHandler.ATTR_ATTACHMENT_TOKEN, wrongTypeToken));
        assertThat(handler.handle(connection("user-1"), envelope(mismatchedType)).isSuccess()).isFalse();

        verifyNoInteractions(sendService);
    }

    private static AttachmentTokenSigner signer() {
        AttachmentTokenProperties props = new AttachmentTokenProperties();
        props.setSecret(SECRET);
        return new AttachmentTokenSigner(props);
    }

    private static ChatMessageHandler handler(LocalMessageSendService sendService, AttachmentTokenSigner signer) {
        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        doNothing().when(guard).ensureSessionActive(any(UserConnection.class));
        return new ChatMessageHandler(
                guard, new ServerProperties(), provider(sendService), provider(signer),
                provider(new SimpleMeterRegistry()));
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }

    private static Message attachmentMessage(ContentType type, String json, Map<String, String> attrs) {
        Message msg = new Message();
        msg.setClientMsgId("c-media-1");
        msg.setReceiverId("user-2");
        msg.setChatType(ChatType.PRIVATE);
        msg.setContentType(type);
        msg.setContent(json.getBytes(StandardCharsets.UTF_8));
        msg.setAttributes(attrs);
        return msg;
    }

    private static ClientEnvelope envelope(Message message) {
        ClientEnvelope env = new ClientEnvelope();
        env.setCommand(CommandType.CHAT_SEND);
        env.setRequestId("req-media-1");
        env.setBody(ProtoMessageMapper.toProto(message).toByteArray());
        return env;
    }

    private static UserConnection connection(String userId) {
        UserConnection conn = new UserConnection();
        conn.setConnectionID("conn-1");
        conn.setUserID(userId);
        conn.setAuthenticated("token");
        ConnectionContext ctx = new ConnectionContext();
        ctx.setConnId("conn-1");
        ctx.setUserId(userId);
        ctx.setSessionId("sess-1");
        ctx.setPlatformCode(PlatformType.IOS);
        ctx.setState(ConnectionState.AUTHENTICATED);
        conn.setContext(ctx);
        return conn;
    }
}
