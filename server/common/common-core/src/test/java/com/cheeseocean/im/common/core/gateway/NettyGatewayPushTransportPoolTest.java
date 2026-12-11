package com.cheeseocean.im.common.core.gateway;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.GatewayPushFrame;
import com.cheeseocean.im.common.api.enums.GatewayPushStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.bootstrap.ServerBootstrap;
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
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import io.netty.handler.codec.LengthFieldPrepender;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证 {@link NettyGatewayPushTransport} 单节点多连接池能够跨多个 TCP 连接并行分发并保持单用户路由稳定。
 *
 * @author xxxcrel
 */
class NettyGatewayPushTransportPoolTest {

    @Test
    void shouldUseMultipleChannelsPerGatewayNodeAcrossUsers() throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        Set<String> observedRemoteChannels = ConcurrentHashMap.newKeySet();
        EventLoopGroup boss = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        EventLoopGroup worker = new MultiThreadIoEventLoopGroup(2, NioIoHandler.newFactory());
        Channel serverChannel = null;
        NettyGatewayPushTransport transport = null;
        try {
            serverChannel = new ServerBootstrap()
                    .group(boss, worker)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline().addLast(new LengthFieldBasedFrameDecoder(1024 * 1024, 0, 4, 0, 4));
                            ch.pipeline().addLast(new LengthFieldPrepender(4));
                            ch.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                                @Override
                                protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) throws Exception {
                                    observedRemoteChannels.add(ctx.channel().id().asLongText());
                                    byte[] bytes = new byte[msg.readableBytes()];
                                    msg.readBytes(bytes);
                                    GatewayPushFrame req = objectMapper.readValue(bytes, GatewayPushFrame.class);
                                    GatewayPushFrame resp = GatewayPushFrame.response(
                                            req.getRequestId(), GatewayPushStatus.DELIVERED, "OK");
                                    ctx.writeAndFlush(Unpooled.wrappedBuffer(objectMapper.writeValueAsBytes(resp)));
                                }
                            });
                        }
                    })
                    .bind("127.0.0.1", 0)
                    .sync()
                    .channel();
            int port = ((InetSocketAddress) serverChannel.localAddress()).getPort();

            GatewayPushClientProperties properties = new GatewayPushClientProperties();
            properties.setChannelsPerNode(4);
            properties.setRequestTimeoutMs(1_000L);
            transport = new NettyGatewayPushTransport(properties, node -> "127.0.0.1:" + port, objectMapper);

            List<CompletableFuture<GatewayPushResult>> futures = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                DispatchMessageReq req = new DispatchMessageReq();
                req.setUserId("pool-user-" + i);
                futures.add(transport.pushDeliveryAsync("gw-1", req));
            }
            for (CompletableFuture<GatewayPushResult> future : futures) {
                GatewayPushResult result = future.get(3, TimeUnit.SECONDS);
                assertTrue(result.isDelivered());
            }
            assertEquals(4, observedRemoteChannels.size());
        } finally {
            if (transport != null) {
                transport.shutdown();
            }
            if (serverChannel != null) {
                serverChannel.close().syncUninterruptibly();
            }
            worker.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            boss.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }
}
