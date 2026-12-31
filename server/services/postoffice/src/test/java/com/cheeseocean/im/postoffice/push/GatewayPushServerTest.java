package com.cheeseocean.im.postoffice.push;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageResp;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchResult;
import com.cheeseocean.im.common.api.dto.dispatch.GatewayPushFrame;
import com.cheeseocean.im.common.api.dto.user.KickoffCommand;
import com.cheeseocean.im.common.api.enums.DispatchResultCode;
import com.cheeseocean.im.common.api.enums.GatewayPushFrameType;
import com.cheeseocean.im.common.api.enums.GatewayPushStatus;
import com.cheeseocean.im.common.api.protocol.ProtoGatewayPushFrameMapper;
import com.cheeseocean.im.common.api.dispatch.OnlineDispatcher;
import com.cheeseocean.im.common.core.gateway.GatewayPushEndpointRegistry;
import com.cheeseocean.im.common.core.node.NodeIdentityProvider;
import com.cheeseocean.im.postoffice.config.PostOfficeProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.server.NettyTransportSupport;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import io.netty.handler.codec.LengthFieldPrepender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class GatewayPushServerTest {

    private GatewayPushServer server;
    private NettyTransportSupport transportSupport;
    private EventLoopGroup clientGroup;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop();
        }
        if (transportSupport != null) {
            transportSupport.shutdown();
        }
        if (clientGroup != null) {
            clientGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }

    @Test
    void classifyDispatchRespDistinguishesDeliveredTerminalMissAndNonTerminalFallback() {
        assertEquals(GatewayPushStatus.DELIVERED, GatewayPushServerHandler.classifyDispatchResp(
                resp(new DispatchResult("c1", true, DispatchResultCode.OK.getCode(), "ok"))));
        assertEquals(GatewayPushStatus.NO_CONN, GatewayPushServerHandler.classifyDispatchResp(
                resp(new DispatchResult("c1", false, DispatchResultCode.CONNECTION_NOT_FOUND.getCode(), "missing"))));
        assertEquals(GatewayPushStatus.UNWRITABLE, GatewayPushServerHandler.classifyDispatchResp(
                resp(new DispatchResult("c1", false, DispatchResultCode.SEND_FAILED.getCode(), "unwritable"))));
        assertEquals(GatewayPushStatus.FAILED, GatewayPushServerHandler.classifyDispatchResp(
                resp(new DispatchResult("c1", false, DispatchResultCode.WRITE_PENDING.getCode(), "pending"))));
        assertEquals(GatewayPushStatus.FAILED, GatewayPushServerHandler.classifyDispatchResp(
                resp(new DispatchResult("c1", false, DispatchResultCode.DELIVERY_IN_PROGRESS.getCode(), "in progress"))));
    }

    @Test
    void serverHandlesDeliveryKickoffPingAndRejectsBadAuthToken() throws Exception {
        GatewayPushServerProperties properties = new GatewayPushServerProperties();
        properties.setEnabled(true);
        properties.setHost("127.0.0.1");
        properties.setPort(0);
        properties.setAuthToken("secret-token");

        PostOfficeProperties serverProperties = new PostOfficeProperties();
        transportSupport = new NettyTransportSupport(serverProperties);

        OnlineDispatcher onlineDispatcher = mock(OnlineDispatcher.class);
        when(onlineDispatcher.dispatchMessage(any()))
                .thenReturn(resp(new DispatchResult("conn-1", true, DispatchResultCode.OK.getCode(), "ok")));
        ConnectionManager connectionManager = mock(ConnectionManager.class);
        NodeIdentityProvider nodeIdentityProvider = mock(NodeIdentityProvider.class);
        when(nodeIdentityProvider.getNodeId()).thenReturn("node-test-1");
        @SuppressWarnings("unchecked")
        ObjectProvider<GatewayPushEndpointRegistry> registryProvider = mock(ObjectProvider.class);
        when(registryProvider.getIfAvailable()).thenReturn(null);

        server = new GatewayPushServer(
                properties, transportSupport, onlineDispatcher, connectionManager,
                nodeIdentityProvider, registryProvider, null);
        server.start();
        Assertions.assertTrue(server.isRunning());
        Assertions.assertEquals(GatewayPushServer.LIFECYCLE_PHASE, server.getPhase());

        BlockingQueue<GatewayPushFrame> responses = new LinkedBlockingQueue<>();
        clientGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        Channel channel = new Bootstrap()
                .group(clientGroup)
                .channel(NioSocketChannel.class)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ch.pipeline().addLast(new LengthFieldBasedFrameDecoder(1024 * 1024, 0, 4, 0, 4));
                        ch.pipeline().addLast(new LengthFieldPrepender(4));
                        ch.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                            @Override
                            protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) throws Exception {
                                byte[] bytes = new byte[msg.readableBytes()];
                                msg.readBytes(bytes);
                                responses.offer(ProtoGatewayPushFrameMapper.parse(bytes));
                            }
                        });
                    }
                })
                .connect("127.0.0.1", server.getBoundPort())
                .sync()
                .channel();

        // 1. 错误 token 被拒绝
        DispatchMessageReq req = new DispatchMessageReq();
        req.setUserId("u1");
        channel.writeAndFlush(Unpooled.wrappedBuffer(
                ProtoGatewayPushFrameMapper.toBytes(GatewayPushFrame.deliveryRequest(1L, "wrong-token", req)))).sync();
        GatewayPushFrame unauthorized = responses.poll(3, TimeUnit.SECONDS);
        assertNotNull(unauthorized);
        assertEquals(GatewayPushStatus.REJECTED.getCode(), unauthorized.getStatusCode());

        // 2. PING -> PONG
        channel.writeAndFlush(Unpooled.wrappedBuffer(
                ProtoGatewayPushFrameMapper.toBytes(GatewayPushFrame.ping(2L, "secret-token")))).sync();
        GatewayPushFrame pong = responses.poll(3, TimeUnit.SECONDS);
        assertNotNull(pong);
        assertEquals(GatewayPushFrameType.PONG.getCode(), pong.getFrameType());

        // 3. 合法 DELIVERY_REQ -> DELIVERED
        channel.writeAndFlush(Unpooled.wrappedBuffer(
                ProtoGatewayPushFrameMapper.toBytes(GatewayPushFrame.deliveryRequest(3L, "secret-token", req)))).sync();
        GatewayPushFrame delivered = responses.poll(3, TimeUnit.SECONDS);
        assertNotNull(delivered);
        assertEquals(GatewayPushStatus.DELIVERED.getCode(), delivered.getStatusCode());

        // 4. 合法 DELIVERY_BATCH_REQ 批量合帧 -> DELIVERY_BATCH_RESP
        DispatchMessageReq batchReq2 = new DispatchMessageReq();
        batchReq2.setUserId("u2");
        channel.writeAndFlush(Unpooled.wrappedBuffer(
                ProtoGatewayPushFrameMapper.toBytes(
                        GatewayPushFrame.deliveryBatchRequest(5L, "secret-token", List.of(req, batchReq2))))).sync();
        GatewayPushFrame batchResp = responses.poll(3, TimeUnit.SECONDS);
        assertNotNull(batchResp);
        assertEquals(GatewayPushFrameType.DELIVERY_BATCH_RESP.getCode(), batchResp.getFrameType());
        assertNotNull(batchResp.getBatchResults());
        assertEquals(2, batchResp.getBatchResults().size());
        assertEquals(GatewayPushStatus.DELIVERED.getCode(), batchResp.getBatchResults().get(0).getStatusCode());
        assertEquals(GatewayPushStatus.DELIVERED.getCode(), batchResp.getBatchResults().get(1).getStatusCode());

        // 5. 合法 KICKOFF_REQ 携带 connectionId + generation fencing
        KickoffCommand kickoff = new KickoffCommand();
        kickoff.setUserId("u1");
        kickoff.setConnectionId("conn-1");
        kickoff.setLoginLeaseGeneration(9L);
        kickoff.setReason("replaced");
        channel.writeAndFlush(Unpooled.wrappedBuffer(
                ProtoGatewayPushFrameMapper.toBytes(GatewayPushFrame.kickoffRequest(4L, "secret-token", kickoff)))).sync();
        GatewayPushFrame kicked = responses.poll(3, TimeUnit.SECONDS);
        assertNotNull(kicked);
        assertEquals(GatewayPushStatus.DELIVERED.getCode(), kicked.getStatusCode());
        verify(connectionManager).kickConnectionById("conn-1", 9L, "replaced");
        channel.close().sync();
    }

    @Test
    void startShouldFailFastWhenRequireAuthTokenEnabledAndTokenBlank() {
        GatewayPushServerProperties properties = new GatewayPushServerProperties();
        properties.setEnabled(true);
        properties.setRequireAuthToken(true);
        properties.setAuthToken("");
        transportSupport = new NettyTransportSupport(new PostOfficeProperties());
        @SuppressWarnings("unchecked")
        ObjectProvider<GatewayPushEndpointRegistry> registryProvider = mock(ObjectProvider.class);
        GatewayPushServer unauthServer = new GatewayPushServer(
                properties, transportSupport, mock(OnlineDispatcher.class), mock(ConnectionManager.class),
                mock(NodeIdentityProvider.class), registryProvider, null);

        Assertions.assertThrows(IllegalStateException.class, unauthServer::start);
    }

    private static DispatchMessageResp resp(DispatchResult... results) {
        DispatchMessageResp resp = new DispatchMessageResp();
        resp.setResults(List.of(results));
        return resp;
    }
}
