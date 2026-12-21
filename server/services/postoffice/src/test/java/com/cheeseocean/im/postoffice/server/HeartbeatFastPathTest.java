package com.cheeseocean.im.postoffice.server;

import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ConnectionState;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.protocol.proto.ProtoClientEnvelope;
import com.cheeseocean.im.postoffice.auth.ConnectionSessionGuard;
import com.cheeseocean.im.postoffice.codec.TcpEnvelopeEncoder;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionContext;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.cheeseocean.im.postoffice.handler.HeartbeatMessageHandler;
import com.cheeseocean.im.postoffice.handler.MessageHandlerFactory;
import com.cheeseocean.im.postoffice.login.LoginLeaseHeartbeatBuffer;
import com.cheeseocean.im.postoffice.service.RouteHeartbeatBuffer;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.InetSocketAddress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证 M1M-03 心跳 EventLoop 快速路径、租约过期回退业务线程池及传输默认参数与 {@code @Sharable} 约束。
 *
 * @author xxxcrel
 */
class HeartbeatFastPathTest {

    @Test
    void validLeaseHeartbeatShouldBypassBusinessExecutorOnTcpAndWs() throws Exception {
        ConnectionManager manager = mock(ConnectionManager.class);
        MessageHandlerFactory factory = mock(MessageHandlerFactory.class);
        BusinessMessageExecutor businessExecutor = mock(BusinessMessageExecutor.class);
        RouteHeartbeatBuffer routeBuffer = mock(RouteHeartbeatBuffer.class);
        LoginLeaseHeartbeatBuffer leaseBuffer = mock(LoginLeaseHeartbeatBuffer.class);
        ServerProperties properties = new ServerProperties();
        ConnectionSessionGuard guard = new ConnectionSessionGuard(properties, null);
        HeartbeatMessageHandler heartbeatHandler = new HeartbeatMessageHandler(routeBuffer, guard, leaseBuffer);
        when(factory.getHandler(CommandType.HEARTBEAT)).thenReturn(heartbeatHandler);

        UserConnection conn = authenticatedConnection(System.currentTimeMillis());
        Channel channel = mock(Channel.class);
        ChannelHandlerContext ctx = mock(ChannelHandlerContext.class);
        when(ctx.channel()).thenReturn(channel);
        when(channel.isActive()).thenReturn(true);
        when(channel.isWritable()).thenReturn(true);
        when(ctx.alloc()).thenReturn(ByteBufAllocator.DEFAULT);
        when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 5148));
        when(manager.getConnectionByChannel(channel)).thenReturn(conn);

        // TCP 快速路径
        TcpServerHandler tcpHandler = new TcpServerHandler(manager, factory, businessExecutor, properties);
        ClientEnvelope tcpPing = new ClientEnvelope();
        tcpPing.setCommand(CommandType.HEARTBEAT);
        tcpPing.setRequestId("hb-tcp-1");
        tcpHandler.channelRead0(ctx, tcpPing);

        ArgumentCaptor<Object> outbound = ArgumentCaptor.forClass(Object.class);
        verify(ctx, times(1)).writeAndFlush(outbound.capture());
        assertTrue(outbound.getValue() instanceof ServerEnvelope);
        assertEquals(CommandType.HEARTBEAT, ((ServerEnvelope) outbound.getValue()).getCommand());
        verify(businessExecutor, never()).submit(any(), any());
        verify(routeBuffer, times(1)).record(conn);
        verify(leaseBuffer, times(1)).record(conn);

        // WS 快速路径
        WsServerHandler wsHandler = new WsServerHandler(manager, factory, businessExecutor, properties);
        byte[] wsPayload = ProtoClientEnvelope.newBuilder()
                .setCommand(CommandType.HEARTBEAT.getCode())
                .setRequestId("hb-ws-1")
                .build().toByteArray();
        wsHandler.channelRead0(ctx, new BinaryWebSocketFrame(Unpooled.wrappedBuffer(wsPayload)));

        verify(ctx, times(2)).writeAndFlush(any());
        verify(businessExecutor, never()).submit(any(), any());
        assertEquals(2L, conn.getHeartbeatCount().get());
    }

    @Test
    void expiredLeaseHeartbeatShouldFallBackToBusinessExecutor() throws Exception {
        ConnectionManager manager = mock(ConnectionManager.class);
        MessageHandlerFactory factory = mock(MessageHandlerFactory.class);
        BusinessMessageExecutor businessExecutor = mock(BusinessMessageExecutor.class);
        when(businessExecutor.submit(any(), any())).thenReturn(true);
        ServerProperties properties = new ServerProperties();
        ConnectionSessionGuard guard = new ConnectionSessionGuard(properties, null);
        HeartbeatMessageHandler heartbeatHandler = new HeartbeatMessageHandler(
                mock(RouteHeartbeatBuffer.class), guard, mock(LoginLeaseHeartbeatBuffer.class));
        when(factory.getHandler(CommandType.HEARTBEAT)).thenReturn(heartbeatHandler);

        // sessionValidatedAt 已超过默认 60s 校验间隔
        UserConnection conn = authenticatedConnection(System.currentTimeMillis() - 120_000L);
        Channel channel = mock(Channel.class);
        ChannelHandlerContext ctx = mock(ChannelHandlerContext.class);
        when(ctx.channel()).thenReturn(channel);
        when(channel.isActive()).thenReturn(true);
        when(channel.isWritable()).thenReturn(true);
        when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 5148));
        when(manager.getConnectionByChannel(channel)).thenReturn(conn);

        TcpServerHandler tcpHandler = new TcpServerHandler(manager, factory, businessExecutor, properties);
        ClientEnvelope tcpPing = new ClientEnvelope();
        tcpPing.setCommand(CommandType.HEARTBEAT);
        tcpPing.setRequestId("hb-expired");
        tcpHandler.channelRead0(ctx, tcpPing);

        verify(businessExecutor, times(1)).submit(any(), any());
    }

    @Test
    void transportDefaultsAndSharableHandlersShouldMatchMillionScaleBudget() {
        ServerProperties props = new ServerProperties();
        assertEquals(0, props.getTcp().getReceiveBufferSize());
        assertEquals(0, props.getTcp().getSendBufferSize());
        assertEquals(16_384, props.getTcp().getBacklog());
        assertEquals(15, props.getTcp().getAuthTimeoutSeconds());
        assertFalse(props.getWebsocket().isCompressionEnabled());
        assertEquals(100L, props.getDelivery().getWriteTimeoutMs());
        assertNotNull(OutboundBackpressureHandler.class.getAnnotation(ChannelHandler.Sharable.class));
        assertNotNull(TcpEnvelopeEncoder.class.getAnnotation(ChannelHandler.Sharable.class));
    }

    private static UserConnection authenticatedConnection(long sessionValidatedAt) {
        UserConnection conn = new UserConnection();
        conn.setConnectionID("conn-fast-1");
        conn.setUserID("u1");
        ConnectionContext context = new ConnectionContext();
        context.setConnId("conn-fast-1");
        context.setUserId("u1");
        context.setSessionId("sess-1");
        context.setState(ConnectionState.AUTHENTICATED);
        context.setSessionValidatedAt(sessionValidatedAt);
        conn.setContext(context);
        conn.setAuthenticated("ticket");
        return conn;
    }
}
