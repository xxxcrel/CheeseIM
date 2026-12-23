package com.cheeseocean.im.postoffice.handler;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.GatewayPushFrame;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ConnectionState;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.GatewayPushStatus;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ProtoGatewayPushFrameMapper;
import com.cheeseocean.im.common.api.protocol.proto.ProtoMessage;
import com.cheeseocean.im.common.api.dispatch.OnlineDispatcher;
import com.cheeseocean.im.common.core.auth.ImTokenAuthenticator;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.postoffice.auth.ConnectionSessionGuard;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.cheeseocean.im.postoffice.push.GatewayPushServerHandler;
import com.cheeseocean.im.postoffice.send.LocalMessageSendService;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * T10 验收：验证网关解析失败、消息正文与异步嵌套异常不向日志和直连推流帧泄露敏感文本，
 * 且异常堆栈在根因处只输出一次并携带 {@code requestId}。
 *
 * @author xxxcrel
 */
class GatewayLoggingSanitizationTest {

    private Logger postofficeLogger;
    private Level originalLevel;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void setUp() {
        postofficeLogger = (Logger) CommonLoggers.POSTOFFICE;
        originalLevel = postofficeLogger.getLevel();
        postofficeLogger.setLevel(Level.DEBUG);
        appender = new ListAppender<>();
        appender.start();
        postofficeLogger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        postofficeLogger.detachAppender(appender);
        postofficeLogger.setLevel(originalLevel);
    }

    @Test
    void parseFailuresShouldNotLogRawDataBytesOrTokenStrings() {
        AuthMessageHandler authHandler = new AuthMessageHandler(
                mock(ConnectionManager.class),
                provider(mock(ImTokenAuthenticator.class)),
                null,
                null);
        UserConnection pendingConn = new UserConnection();
        pendingConn.setConnectionID("conn-parse-1");

        ClientEnvelope badAuth = new ClientEnvelope();
        badAuth.setCommand(CommandType.AUTH);
        badAuth.setRequestId("req-bad-auth");
        badAuth.setBody("SENSITIVE_RAW_AUTH_BYTES".getBytes(StandardCharsets.UTF_8));
        MessageHandler.HandleResult authRes = authHandler.handle(pendingConn, badAuth);
        assertFalse(authRes.isSuccess());

        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        doNothing().when(guard).ensureSessionActive(any(UserConnection.class));
        ChatSendMessageHandler sendHandler = new ChatSendMessageHandler(
                guard, new ServerProperties(), mock(LocalMessageSendService.class), null, null);
        UserConnection authConn = authenticatedConn("u1", "conn-parse-2");

        ClientEnvelope badSend = new ClientEnvelope();
        badSend.setCommand(CommandType.CHAT_SEND);
        badSend.setRequestId("req-bad-send");
        badSend.setBody("SENSITIVE_RAW_CHAT_BYTES".getBytes(StandardCharsets.UTF_8));
        MessageHandler.HandleResult sendRes = sendHandler.handleAsync(authConn, badSend).join();
        assertFalse(sendRes.isSuccess());

        for (ILoggingEvent event : appender.list) {
            String rendered = renderEvent(event);
            assertFalse(rendered.contains("SENSITIVE_RAW_AUTH_BYTES"), rendered);
            assertFalse(rendered.contains("SENSITIVE_RAW_CHAT_BYTES"), rendered);
        }
        assertTrue(appender.list.stream().anyMatch(e ->
                e.getLevel() == Level.DEBUG && e.getFormattedMessage().contains("req-bad-auth")));
        assertTrue(appender.list.stream().anyMatch(e ->
                e.getLevel() == Level.DEBUG && e.getFormattedMessage().contains("req-bad-send")));
    }

    @Test
    void chatSendAsyncNestedFailureShouldKeepRequestIdAndHideMessageBodyAndNestedExceptionMessages() {
        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        doNothing().when(guard).ensureSessionActive(any(UserConnection.class));
        LocalMessageSendService sendService = mock(LocalMessageSendService.class);
        IllegalStateException cause = new IllegalStateException(
                "https://s3.internal/media?X-Amz-Signature=SENSITIVE_SIGNED_URL");
        when(sendService.sendMessageAsync(any())).thenReturn(CompletableFuture.failedFuture(
                new RuntimeException("SENSITIVE_OUTER_MSG", cause)));

        ChatSendMessageHandler sendHandler = new ChatSendMessageHandler(
                guard, new ServerProperties(), sendService, null, null);
        UserConnection conn = authenticatedConn("u-send", "conn-send-1");

        ProtoMessage protoMsg = ProtoMessage.newBuilder()
                .setClientMsgId("cmsg-t10-1")
                .setReceiverId("u-recv")
                .setChatType(ChatType.PRIVATE.getCode())
                .setContentType(ContentType.TEXT.getCode())
                .setContent(com.google.protobuf.ByteString.copyFromUtf8("SENSITIVE_USER_BODY_TEXT"))
                .build();
        ClientEnvelope env = new ClientEnvelope();
        env.setCommand(CommandType.CHAT_SEND);
        env.setRequestId("req-chat-t10");
        env.setBody(protoMsg.toByteArray());

        MessageHandler.HandleResult result = sendHandler.handleAsync(conn, env).join();
        assertFalse(result.isSuccess());
        assertEquals("req-chat-t10", result.getResponseEnvelope().getRequestId());

        List<ILoggingEvent> errors = appender.list.stream()
                .filter(e -> e.getLevel() == Level.ERROR)
                .toList();
        assertEquals(1, errors.size());
        assertTrue(errors.get(0).getFormattedMessage().contains("req-chat-t10"));

        for (ILoggingEvent event : appender.list) {
            String rendered = renderEvent(event);
            assertFalse(rendered.contains("SENSITIVE_USER_BODY_TEXT"), rendered);
            assertFalse(rendered.contains("SENSITIVE_OUTER_MSG"), rendered);
            assertFalse(rendered.contains("SENSITIVE_SIGNED_URL"), rendered);
        }
    }

    @Test
    void gatewayPushServerHandlerShouldNotLeakExceptionMessageIntoResponseOrLogs() throws Exception {
        OnlineDispatcher dispatcher = mock(OnlineDispatcher.class);
        when(dispatcher.dispatchMessage(any())).thenThrow(
                new RuntimeException("SENSITIVE_PUSH_HANDLER_EX"));

        GatewayPushServerHandler handler = new GatewayPushServerHandler(
                dispatcher,
                mock(ConnectionManager.class),
                Executors.newSingleThreadExecutor(),
                new java.util.concurrent.ExecutorService[]{Executors.newSingleThreadExecutor()},
                null,
                null);
        EmbeddedChannel channel = new EmbeddedChannel(handler);
        try {
            DispatchMessageReq req = new DispatchMessageReq();
            req.setUserId("u1");
            GatewayPushFrame reqFrame = GatewayPushFrame.deliveryRequest(77L, null, req);
            byte[] bytes = ProtoGatewayPushFrameMapper.toBytes(reqFrame);
            channel.writeInbound(Unpooled.wrappedBuffer(bytes));

            ByteBuf outbound = null;
            for (int i = 0; i < 20 && outbound == null; i++) {
                Thread.sleep(10L);
                channel.runPendingTasks();
                outbound = channel.readOutbound();
            }
            byte[] respBytes = new byte[outbound.readableBytes()];
            outbound.readBytes(respBytes);
            outbound.release();
            GatewayPushFrame respFrame = ProtoGatewayPushFrameMapper.parse(respBytes);
            assertEquals(GatewayPushStatus.FAILED.getCode(), respFrame.getStatusCode());
            assertFalse(respFrame.getMessage().contains("SENSITIVE_PUSH_HANDLER_EX"));
            for (ILoggingEvent event : appender.list) {
                assertFalse(renderEvent(event).contains("SENSITIVE_PUSH_HANDLER_EX"));
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    private static UserConnection authenticatedConn(String userId, String connId) {
        UserConnection conn = new UserConnection();
        conn.setUserID(userId);
        conn.setConnectionID(connId);
        conn.setPlatformType(PlatformType.WEB);
        conn.setState(ConnectionState.AUTHENTICATED);
        return conn;
    }

    private static String renderEvent(ILoggingEvent event) {
        StringBuilder sb = new StringBuilder(event.getFormattedMessage());
        IThrowableProxy proxy = event.getThrowableProxy();
        while (proxy != null) {
            sb.append(' ').append(proxy.getClassName()).append(':').append(proxy.getMessage());
            proxy = proxy.getCause();
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }
}
