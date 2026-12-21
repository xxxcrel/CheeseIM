package com.cheeseocean.im.common.core.gateway;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.GatewayPushFrame;
import com.cheeseocean.im.common.api.enums.GatewayPushStatus;
import com.cheeseocean.im.common.api.protocol.ProtoGatewayPushFrameMapper;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P1-02 网关直连推流并发治理测试：
 * 1. 冷建连并发突增下严格遵守 maxInFlightPerNode，不得超发；
 * 2. 超时与断连并发竞态下许可恰好释放一次（无泄漏、无负数）；
 * 3. 小上限配置不被静默抬高，并在所有请求结束后归零可复用。
 */
class P102GatewayConcurrencyTest {

    private NettyGatewayPushTransport transport;
    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private Channel serverChannel;

    @AfterEach
    void tearDown() {
        if (transport != null) {
            transport.shutdown();
            transport = null;
        }
        if (serverChannel != null) {
            serverChannel.close().syncUninterruptibly();
            serverChannel = null;
        }
        if (bossGroup != null) {
            bossGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            bossGroup = null;
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            workerGroup = null;
        }
    }

    @Test
    void coldConnectBurstMustNotOvershootMaxInFlightPerNode() throws Exception {
        CountDownLatch releaseResponses = new CountDownLatch(1);
        AtomicInteger serverReceived = new AtomicInteger();
        int port = startServer((ctx, req) -> {
            serverReceived.incrementAndGet();
            CompletableFuture.runAsync(() -> {
                try {
                    releaseResponses.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                GatewayPushFrame resp = GatewayPushFrame.response(
                        req.getRequestId(), GatewayPushStatus.DELIVERED, "OK");
                ctx.writeAndFlush(Unpooled.wrappedBuffer(ProtoGatewayPushFrameMapper.toBytes(resp)));
            });
        });

        int cap = 8;
        int totalRequests = 40;

        GatewayPushClientProperties properties = new GatewayPushClientProperties();
        properties.setEnabled(true);
        properties.setChannelsPerNode(1);
        properties.setMaxInFlightPerNode(cap);
        properties.setRequestTimeoutMs(2_000L);
        properties.setConnectTimeoutMs(1_000);
        transport = new NettyGatewayPushTransport(properties, node -> "127.0.0.1:" + port);

        List<CompletableFuture<GatewayPushResult>> futures = new ArrayList<>(totalRequests);
        for (int i = 0; i < totalRequests; i++) {
            DispatchMessageReq req = new DispatchMessageReq();
            req.setUserId("u-" + i);
            futures.add(transport.pushDeliveryAsync("gw-cold", req));
        }

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (serverReceived.get() < cap && System.nanoTime() < deadline) {
            Thread.sleep(10L);
        }
        Thread.sleep(80L);

        int observedAtServer = serverReceived.get();
        releaseResponses.countDown();

        int delivered = 0;
        int limited = 0;
        for (CompletableFuture<GatewayPushResult> future : futures) {
            GatewayPushResult result = future.get(3, TimeUnit.SECONDS);
            if (result.isDelivered()) {
                delivered++;
            } else if (result.failureReason() == GatewayPushFailureReason.INFLIGHT_LIMIT) {
                limited++;
            }
        }

        assertTrue(observedAtServer <= cap,
                "服务端同时收到在途帧数不得超过 maxInFlightPerNode=" + cap + "，实际=" + observedAtServer);
        assertEquals(cap, delivered, "应恰好放行 cap 个请求");
        assertEquals(totalRequests - cap, limited, "超出 cap 的请求应返回类型化 INFLIGHT_LIMIT");
        assertEquals(0, transport.inFlightCount("gw-cold"), "所有请求结束后在途许可计数必须精确归零");
    }

    @Test
    void timeoutAndDisconnectRaceShouldReleaseInFlightPermitExactlyOnceAndRemainReusable() throws Exception {
        AtomicBoolean dropConnections = new AtomicBoolean(true);
        AtomicInteger receivedDuringDrop = new AtomicInteger();
        int port = startServer((ctx, req) -> {
            if (dropConnections.get()) {
                if (receivedDuringDrop.incrementAndGet() >= 4) {
                    // 接近 requestTimeoutMs 时刻主动断连，制造超时回调与 channelInactive 竞态。
                    CompletableFuture.delayedExecutor(35, TimeUnit.MILLISECONDS)
                            .execute(ctx::close);
                }
                return;
            }
            GatewayPushFrame resp = GatewayPushFrame.response(
                    req.getRequestId(), GatewayPushStatus.DELIVERED, "OK");
            ctx.writeAndFlush(Unpooled.wrappedBuffer(ProtoGatewayPushFrameMapper.toBytes(resp)));
        });

        GatewayPushClientProperties properties = new GatewayPushClientProperties();
        properties.setEnabled(true);
        properties.setChannelsPerNode(1);
        properties.setMaxInFlightPerNode(4);
        properties.setRequestTimeoutMs(50L);
        properties.setCircuitBreakerFailureThreshold(20);
        properties.setTimeoutCircuitBreakerFailureThreshold(20);
        transport = new NettyGatewayPushTransport(properties, node -> "127.0.0.1:" + port);

        List<CompletableFuture<GatewayPushResult>> firstWave = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            DispatchMessageReq req = new DispatchMessageReq();
            req.setUserId("race-u-" + i);
            firstWave.add(transport.pushDeliveryAsync("gw-race", req));
        }

        for (CompletableFuture<GatewayPushResult> future : firstWave) {
            GatewayPushResult result = future.get(3, TimeUnit.SECONDS);
            assertTrue(result.isRetryableFailure());
            assertTrue(result.failureReason() == GatewayPushFailureReason.TIMEOUT
                    || result.failureReason() == GatewayPushFailureReason.TRANSPORT_ERROR);
        }
        assertEquals(0, transport.inFlightCount("gw-race"), "超时与断连竞态后在途许可必须恰好归零");

        // 恢复服务端响应后，后续请求必须能够立即复用许可正常送达。
        dropConnections.set(false);
        properties.setRequestTimeoutMs(1_000L);
        DispatchMessageReq probe = new DispatchMessageReq();
        probe.setUserId("recovered-u");
        GatewayPushResult recovered = transport.pushDelivery("gw-race", probe);
        assertTrue(recovered.isDelivered(), "许可释放干净后后续请求应正常送达");
        assertEquals(0, transport.inFlightCount("gw-race"));
    }

    @FunctionalInterface
    private interface FrameAction {
        void handle(ChannelHandlerContext ctx, GatewayPushFrame req);
    }

    private int startServer(FrameAction action) throws Exception {
        bossGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        workerGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        serverChannel = new ServerBootstrap()
                .group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ch.pipeline().addLast(new LengthFieldBasedFrameDecoder(1024 * 1024, 0, 4, 0, 4));
                        ch.pipeline().addLast(new LengthFieldPrepender(4));
                        ch.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                            @Override
                            protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) throws Exception {
                                byte[] bytes = new byte[msg.readableBytes()];
                                msg.readBytes(bytes);
                                GatewayPushFrame req = ProtoGatewayPushFrameMapper.parse(bytes);
                                action.handle(ctx, req);
                            }
                        });
                    }
                })
                .bind("127.0.0.1", 0)
                .sync()
                .channel();
        return ((InetSocketAddress) serverChannel.localAddress()).getPort();
    }
}
