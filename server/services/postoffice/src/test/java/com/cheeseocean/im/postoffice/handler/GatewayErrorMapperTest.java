package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.conversation.DeliveryStateService;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.conversation.TypingStateService;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ConnectionState;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.message.MessageMutationService;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.protocol.proto.ProtoAuthRequest;
import com.cheeseocean.im.common.api.protocol.proto.ProtoChatRevokeCommand;
import com.cheeseocean.im.common.core.auth.ImTokenAuthenticator;
import com.cheeseocean.im.common.core.node.LifecycleStateProvider;
import com.cheeseocean.im.postoffice.connection.ConnectionSessionGuard;
import com.cheeseocean.im.postoffice.config.PostOfficeProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.cheeseocean.im.postoffice.connection.LoginLeaseHeartbeatBuffer;
import com.cheeseocean.im.postoffice.server.BusinessMessageExecutor;
import com.cheeseocean.im.postoffice.server.TcpServerHandler;
import com.cheeseocean.im.postoffice.server.WsServerHandler;
import com.cheeseocean.im.postoffice.connection.RouteHeartbeatBuffer;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证 {@link GatewayErrorMapper} 与各网关处理器、通道基类的统一错误编码和断连语义。
 *
 * @author xxxcrel
 */
class GatewayErrorMapperTest {

    @Test
    void authHandlerShouldReturn1703AndCloseWhenNodeDraining() {
        LifecycleStateProvider lifecycle = mock(LifecycleStateProvider.class);
        when(lifecycle.isDrainingOrStopping()).thenReturn(true);
        AuthMessageHandler handler = new AuthMessageHandler(
                mock(ConnectionManager.class),
                provider(mock(ImTokenAuthenticator.class)),
                null,
                provider(lifecycle));

        UserConnection conn = new UserConnection();
        conn.setConnectionId("conn-drain");
        ClientEnvelope env = new ClientEnvelope();
        env.setCommand(CommandType.AUTH);
        env.setRequestId("req-drain-1703");
        env.setBody(ProtoAuthRequest.newBuilder().setToken("tok").build().toByteArray());

        MessageHandler.HandleResult result = handler.handle(conn, env);
        assertFalse(result.isSuccess());
        assertTrue(result.isShouldClose());
        assertEquals("req-drain-1703", result.getResponseEnvelope().getRequestId());
        assertEquals(ErrorCode.NODE_DRAINING.getCode(), errorCode(result.getResponseEnvelope()));
    }

    @Test
    void unauthenticatedCommandsShouldReturn1701WithoutClosingConnection() {
        UserConnection unauth = new UserConnection();
        unauth.setConnectionId("conn-unauth");
        unauth.setState(ConnectionState.PENDING);

        ConnectionSessionGuard guard = new ConnectionSessionGuard(new PostOfficeProperties(), null);
        ChatSendMessageHandler sendHandler = new ChatSendMessageHandler(
                guard, new PostOfficeProperties(), mock(GatewayMessageSender.class), null, null);
        ChatReadMessageHandler readHandler = new ChatReadMessageHandler(guard);
        ChatDeliveryMessageHandler deliveryHandler = new ChatDeliveryMessageHandler(guard);
        ChatTypingMessageHandler typingHandler = new ChatTypingMessageHandler(guard);
        ChatRevokeMessageHandler revokeHandler = new ChatRevokeMessageHandler(guard);
        HeartbeatMessageHandler hbHandler = new HeartbeatMessageHandler(
                mock(RouteHeartbeatBuffer.class), guard, mock(LoginLeaseHeartbeatBuffer.class));

        for (MessageHandler h : new MessageHandler[]{
                sendHandler, readHandler, deliveryHandler, typingHandler, revokeHandler, hbHandler}) {
            ClientEnvelope env = new ClientEnvelope();
            env.setCommand(h.getSupportedCommand());
            env.setRequestId("req-unauth-1");
            env.setBody(new byte[0]);
            MessageHandler.HandleResult result = h.handle(unauth, env);
            assertFalse(result.isSuccess());
            assertFalse(result.isShouldClose(), () -> "Unauthenticated rejection must not close: " + h.getSupportedCommand());
            assertEquals(ErrorCode.CONNECTION_NOT_AUTHENTICATED.getCode(), errorCode(result.getResponseEnvelope()));
        }
    }

    @Test
    void chatSendOversizedFrameAndAsyncExceptionShouldUse1702And1005WithoutClosing() {
        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        doNothing().when(guard).ensureSessionActive(any(UserConnection.class));
        GatewayMessageSender sendService = mock(GatewayMessageSender.class);
        PostOfficeProperties props = new PostOfficeProperties();
        props.getMessageLimits().setMaxEnvelopeBodyBytes(4);
        ChatSendMessageHandler handler = new ChatSendMessageHandler(guard, props, sendService, null, null);

        UserConnection conn = authenticatedConnection();
        ClientEnvelope oversized = new ClientEnvelope();
        oversized.setCommand(CommandType.CHAT_SEND);
        oversized.setRequestId("req-frame-1702");
        oversized.setBody(new byte[10]);

        MessageHandler.HandleResult oversizedResult = handler.handle(conn, oversized);
        assertFalse(oversizedResult.isSuccess());
        assertFalse(oversizedResult.isShouldClose());
        assertEquals(ErrorCode.FRAME_TOO_LARGE.getCode(), errorCode(oversizedResult.getResponseEnvelope()));

        props.getMessageLimits().setMaxEnvelopeBodyBytes(65536);
        when(sendService.sendMessageAsync(any()))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("INTERNAL_SECRET_CAUSE")));

        ClientEnvelope valid = new ClientEnvelope();
        valid.setCommand(CommandType.CHAT_SEND);
        valid.setRequestId("req-async-err");
        valid.setBody(com.cheeseocean.im.common.api.protocol.ProtoMessageMapper.toProto(sampleMessage()).toByteArray());

        MessageHandler.HandleResult asyncErr = handler.handle(conn, valid);
        assertFalse(asyncErr.isSuccess());
        assertFalse(asyncErr.isShouldClose());
        assertEquals(ErrorCode.INTERNAL_ERROR.getCode(), errorCode(asyncErr.getResponseEnvelope()));
        assertFalse(errorMessage(asyncErr.getResponseEnvelope()).contains("INTERNAL_SECRET_CAUSE"));

        assertEquals(
                ErrorCode.SERVICE_UNAVAILABLE,
                GatewayErrorMapper.mapException(new CompletionException(new RejectedExecutionException("pool full"))));
    }

    @Test
    void businessRejectionsInRevokeReadDeliveryTypingShouldPreserveCodeAndKeepConnectionOpen() {
        ConnectionSessionGuard guard = mock(ConnectionSessionGuard.class);
        doNothing().when(guard).ensureSessionActive(any(UserConnection.class));
        UserConnection conn = authenticatedConnection();

        MessageMutationService mutationService = mock(MessageMutationService.class);
        when(mutationService.revoke(anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new BusinessException(ErrorCode.MESSAGE_REVOKE_FORBIDDEN, "SECRET_REASON"));
        ChatRevokeMessageHandler revokeHandler = new ChatRevokeMessageHandler(guard);
        ReflectionTestUtils.setField(revokeHandler, "messageMutationService", mutationService);

        ClientEnvelope revokeEnv = new ClientEnvelope();
        revokeEnv.setCommand(CommandType.CHAT_REVOKE);
        revokeEnv.setRequestId("req-revoke-1503");
        revokeEnv.setBody(ProtoChatRevokeCommand.newBuilder()
                .setConversationId("s:u1:u2").setServerMsgId("srv-1").build().toByteArray());
        MessageHandler.HandleResult revokeRes = revokeHandler.handle(conn, revokeEnv);
        assertFalse(revokeRes.isSuccess());
        assertFalse(revokeRes.isShouldClose());
        assertEquals(ErrorCode.MESSAGE_REVOKE_FORBIDDEN.getCode(), errorCode(revokeRes.getResponseEnvelope()));
        assertFalse(errorMessage(revokeRes.getResponseEnvelope()).contains("SECRET_REASON"));

        ReadStateService readService = mock(ReadStateService.class);
        when(readService.acknowledge(anyString(), anyString(), any(Long.class)))
                .thenThrow(new BusinessException(ErrorCode.CONVERSATION_ACCESS_DENIED));
        ChatReadMessageHandler readHandler = new ChatReadMessageHandler(guard);
        ReflectionTestUtils.setField(readHandler, "readStateService", readService);
        ClientEnvelope readEnv = new ClientEnvelope();
        readEnv.setCommand(CommandType.CHAT_READ);
        readEnv.setRequestId("req-read-1201");
        readEnv.setBody(com.cheeseocean.im.common.api.protocol.proto.ProtoChatReadCommand.newBuilder()
                .setConversationId("s:u1:u2").setReadSeq(1L).build().toByteArray());
        MessageHandler.HandleResult readRes = readHandler.handle(conn, readEnv);
        assertFalse(readRes.isShouldClose());
        assertEquals(ErrorCode.CONVERSATION_ACCESS_DENIED.getCode(), errorCode(readRes.getResponseEnvelope()));

        DeliveryStateService deliveryService = mock(DeliveryStateService.class);
        when(deliveryService.acknowledge(anyString(), anyString(), anyString(), any(Long.class), anyString()))
                .thenThrow(new BusinessException(ErrorCode.CONVERSATION_ACCESS_DENIED));
        ChatDeliveryMessageHandler deliveryHandler = new ChatDeliveryMessageHandler(guard);
        ReflectionTestUtils.setField(deliveryHandler, "deliveryStateService", deliveryService);
        ClientEnvelope delEnv = new ClientEnvelope();
        delEnv.setCommand(CommandType.CHAT_DELIVERY);
        delEnv.setRequestId("req-del-1201");
        delEnv.setBody(com.cheeseocean.im.common.api.protocol.proto.ProtoChatDeliveryAckCommand.newBuilder()
                .setConversationId("s:u1:u2").setDeviceId("dev-1").setOpId("op-1").setMaxDeliveredSeq(5L)
                .build().toByteArray());
        MessageHandler.HandleResult delRes = deliveryHandler.handle(conn, delEnv);
        assertFalse(delRes.isShouldClose());
        assertEquals(ErrorCode.CONVERSATION_ACCESS_DENIED.getCode(), errorCode(delRes.getResponseEnvelope()));

        TypingStateService typingService = mock(TypingStateService.class);
        when(typingService.publish(anyString(), anyString(), any(), any(Integer.class))).thenReturn(null);
        ChatTypingMessageHandler typingHandler = new ChatTypingMessageHandler(guard);
        ReflectionTestUtils.setField(typingHandler, "typingStateService", typingService);
        ClientEnvelope typeEnv = new ClientEnvelope();
        typeEnv.setCommand(CommandType.CHAT_TYPING);
        typeEnv.setRequestId("req-type-1201");
        typeEnv.setBody(com.cheeseocean.im.common.api.protocol.proto.ProtoChatTypingCommand.newBuilder()
                .setConversationId("s:u1:u2").setAction(1).build().toByteArray());
        MessageHandler.HandleResult typeRes = typingHandler.handle(conn, typeEnv);
        assertFalse(typeRes.isShouldClose());
        assertEquals(ErrorCode.CONVERSATION_ACCESS_DENIED.getCode(), errorCode(typeRes.getResponseEnvelope()));
    }

    @Test
    void gatewayChannelHandlerShouldNotFabricateRequestIdOnDecodeFailureAndShouldUse1902OnQueueFull() throws Exception {
        ConnectionManager manager = mock(ConnectionManager.class);
        MessageHandlerRegistry factory = mock(MessageHandlerRegistry.class);
        BusinessMessageExecutor executor = mock(BusinessMessageExecutor.class);

        Channel channel = mock(Channel.class);
        ChannelHandlerContext ctx = mock(ChannelHandlerContext.class);
        when(ctx.channel()).thenReturn(channel);
        when(ctx.alloc()).thenReturn(io.netty.buffer.ByteBufAllocator.DEFAULT);
        when(channel.isActive()).thenReturn(true);
        when(channel.isWritable()).thenReturn(true);
        when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 5147));

        WsServerHandler wsHandler = new WsServerHandler(manager, factory, executor, new PostOfficeProperties());
        // 损坏帧无法提取 requestId 时不伪造 "system"
        wsHandler.channelRead(ctx, new BinaryWebSocketFrame(Unpooled.wrappedBuffer(new byte[]{0x01, 0x02, (byte) 0xFF})));

        ArgumentCaptor<Object> outbound = ArgumentCaptor.forClass(Object.class);
        verify(ctx).writeAndFlush(outbound.capture());
        BinaryWebSocketFrame frame = (BinaryWebSocketFrame) outbound.getValue();
        byte[] bytes = new byte[frame.content().readableBytes()];
        frame.content().getBytes(frame.content().readerIndex(), bytes);
        com.cheeseocean.im.common.api.protocol.proto.ProtoServerEnvelope parsed =
                com.cheeseocean.im.common.api.protocol.proto.ProtoServerEnvelope.parseFrom(bytes);
        assertEquals("", parsed.getRequestId());
        assertEquals(ErrorCode.INVALID_PARAM.getCode(), parsed.getError().getCode());
        frame.release();

        // 业务队列满载时返回 1902 SERVICE_UNAVAILABLE 而非 503
        when(manager.getConnectionByChannel(channel)).thenReturn(authenticatedConnection());
        when(executor.submit(any(Channel.class), any(Runnable.class))).thenReturn(false);
        TcpServerHandler tcpHandler = new TcpServerHandler(manager, factory, executor, new PostOfficeProperties());
        ClientEnvelope req = new ClientEnvelope();
        req.setCommand(CommandType.CHAT_SEND);
        req.setRequestId("req-busy-1");
        req.setBody(new byte[0]);
        tcpHandler.channelRead(ctx, req);

        ArgumentCaptor<Object> tcpOut = ArgumentCaptor.forClass(Object.class);
        verify(ctx, org.mockito.Mockito.times(2)).writeAndFlush(tcpOut.capture());
        ServerEnvelope busyEnvelope = (ServerEnvelope) tcpOut.getValue();
        assertEquals("req-busy-1", busyEnvelope.getRequestId());
        assertEquals(ErrorCode.SERVICE_UNAVAILABLE.getCode(), errorCode(busyEnvelope));
    }

    private static com.cheeseocean.im.common.api.dto.message.Message sampleMessage() {
        com.cheeseocean.im.common.api.dto.message.Message msg = new com.cheeseocean.im.common.api.dto.message.Message();
        msg.setClientMsgId("c-1");
        msg.setReceiverId("u2");
        msg.setContent("hi".getBytes());
        msg.setContentType(com.cheeseocean.im.common.api.enums.ContentType.TEXT);
        msg.setChatType(com.cheeseocean.im.common.api.enums.ChatType.PRIVATE);
        return msg;
    }

    private static UserConnection authenticatedConnection() {
        UserConnection conn = new UserConnection();
        conn.setConnectionId("conn-1");
        conn.setUserId("u1");
        conn.setDeviceId("dev-1");
        conn.setSessionId("sess-1");
        conn.markAuthenticated();
        conn.setState(ConnectionState.AUTHENTICATED);
        return conn;
    }

    private static int errorCode(ServerEnvelope envelope) {
        assertNotNull(envelope);
        assertEquals(CommandType.ERROR, envelope.getCommand());
        return ((Number) ((Map<?, ?>) envelope.getBody()).get("code")).intValue();
    }

    private static String errorMessage(ServerEnvelope envelope) {
        return String.valueOf(((Map<?, ?>) envelope.getBody()).get("message"));
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }
}
