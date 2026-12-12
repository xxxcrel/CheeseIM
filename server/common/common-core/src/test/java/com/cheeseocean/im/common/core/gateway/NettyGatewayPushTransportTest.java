package com.cheeseocean.im.common.core.gateway;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.GatewayPushFrame;
import com.cheeseocean.im.common.api.dto.user.KickoffCommand;
import com.cheeseocean.im.common.api.enums.GatewayPushFrameType;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author xxxcrel
 */
class NettyGatewayPushTransportTest {

    private NettyGatewayPushTransport transport;
    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private Channel serverChannel;

    @AfterEach
    void tearDown() {
        if (transport != null) {
            transport.shutdown();
        }
        if (serverChannel != null) {
            serverChannel.close().syncUninterruptibly();
        }
        if (bossGroup != null) {
            bossGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }

    @Test
    void pushDeliveryAndKickoffMultiplexResponsesAndRespectTerminalStatuses() throws Exception {
        AtomicReference<GatewayPushStatus> nextStatus = new AtomicReference<>(GatewayPushStatus.DELIVERED);
        int port = startMockServer(nextStatus);

        GatewayPushClientProperties properties = new GatewayPushClientProperties();
        properties.setEnabled(true);
        properties.setRequestTimeoutMs(500L);
        transport = new NettyGatewayPushTransport(properties, node -> "127.0.0.1:" + port);

        DispatchMessageReq req = new DispatchMessageReq();
        req.setUserId("u1");

        GatewayPushResult delivered = transport.pushDelivery("node-1", req);
        assertTrue(delivered.isDelivered());

        KickoffCommand kickoff = new KickoffCommand();
        kickoff.setUserId("u1");
        kickoff.setConnectionId("conn-1");
        assertTrue(transport.pushKickoff("node-1", kickoff).isDelivered());

        nextStatus.set(GatewayPushStatus.NO_CONN);
        GatewayPushResult noConn = transport.pushDelivery("node-1", req);
        assertTrue(noConn.isTerminalMiss());
        assertEquals(GatewayPushStatus.NO_CONN, noConn.status());

        nextStatus.set(GatewayPushStatus.UNWRITABLE);
        GatewayPushResult unwritable = transport.pushDelivery("node-1", req);
        assertTrue(unwritable.isTerminalMiss());
        assertEquals(GatewayPushStatus.UNWRITABLE, unwritable.status());

        nextStatus.set(GatewayPushStatus.DELIVERED);
        DispatchMessageReq req2 = new DispatchMessageReq();
        req2.setUserId("u2");
        List<GatewayPushResult> batchResults = transport.pushDeliveryBatchAsync("node-1", List.of(req, req2))
                .get(3, TimeUnit.SECONDS);
        assertEquals(2, batchResults.size());
        assertTrue(batchResults.get(0).isDelivered());
        assertTrue(batchResults.get(1).isDelivered());
    }

    @Test
    void missingEndpointReturnsEndpointMissingNonRetryable() {
        GatewayPushClientProperties properties = new GatewayPushClientProperties();
        properties.setEnabled(true);
        properties.setConnectTimeoutMs(100);
        properties.setCircuitBreakerFailureThreshold(2);
        properties.setCircuitBreakerOpenMs(5_000L);

        transport = new NettyGatewayPushTransport(properties, node -> null);
        DispatchMessageReq req = new DispatchMessageReq();
        req.setUserId("u1");

        GatewayPushResult result = transport.pushDelivery("node-missing", req);
        assertFalse(result.transportReachable());
        assertTrue(result.isEndpointMissing());
        assertFalse(result.isRetryableFailure());
        assertEquals(GatewayPushResult.DETAIL_ENDPOINT_MISSING, result.detail());
    }

    @Test
    void circuitBreakerShouldOpenOnTransportFailuresAndRecoverViaHalfOpenProbe() throws Exception {
        AtomicReference<GatewayPushStatus> nextStatus = new AtomicReference<>(GatewayPushStatus.DELIVERED);
        int port = startMockServer(nextStatus);
        AtomicReference<String> endpoint = new AtomicReference<>("127.0.0.1:1");

        GatewayPushClientProperties properties = new GatewayPushClientProperties();
        properties.setEnabled(true);
        properties.setConnectTimeoutMs(100);
        properties.setRequestTimeoutMs(200L);
        properties.setCircuitBreakerFailureThreshold(2);
        properties.setCircuitBreakerOpenMs(1_000L);
        properties.setEndpointCacheTtlMs(1_000L);
        transport = new NettyGatewayPushTransport(properties, node -> endpoint.get());

        DispatchMessageReq req = new DispatchMessageReq();
        req.setUserId("u1");

        // 连续 2 次连接失败触发熔断。
        assertTrue(transport.pushDelivery("node-cb", req).isRetryableFailure());
        assertTrue(transport.pushDelivery("node-cb", req).isRetryableFailure());
        assertTrue(transport.remainingCircuitOpenMillis("node-cb") > 0L);

        // 熔断窗口内直接返回 circuit_open。
        GatewayPushResult openResult = transport.pushDelivery("node-cb", req);
        assertEquals("circuit_open", openResult.detail());

        // 切换为可用地址并等待熔断窗口到期，单次 HALF_OPEN 探活成功后关闭熔断。
        endpoint.set("127.0.0.1:" + port);
        Thread.sleep(1_100L);
        GatewayPushResult recovered = transport.pushDelivery("node-cb", req);
        assertTrue(recovered.isDelivered());
        assertEquals(0L, transport.remainingCircuitOpenMillis("node-cb"));
    }

    @Test
    void localAwareTransportShouldBypassNetworkForLocalNodeAndDelegateRemoteNodes() throws Exception {
        AtomicInteger localCalls = new AtomicInteger();
        AtomicInteger remoteCalls = new AtomicInteger();
        AsyncGatewayPushTransport remoteDelegate = new AsyncGatewayPushTransport() {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public boolean supportsBatchDelivery() {
                return true;
            }

            @Override
            public GatewayPushResult pushDelivery(String gatewayNode, DispatchMessageReq req) {
                remoteCalls.incrementAndGet();
                return GatewayPushResult.delivered();
            }

            @Override
            public CompletableFuture<GatewayPushResult> pushDeliveryAsync(String gatewayNode, DispatchMessageReq req) {
                remoteCalls.incrementAndGet();
                return CompletableFuture.completedFuture(GatewayPushResult.delivered());
            }

            @Override
            public GatewayPushResult pushKickoff(String gatewayNode, KickoffCommand command) {
                remoteCalls.incrementAndGet();
                return GatewayPushResult.delivered();
            }
        };
        LocalGatewayDeliveryHandler localHandler = new LocalGatewayDeliveryHandler() {
            @Override
            public String localNodeId() {
                return "node-local";
            }

            @Override
            public CompletableFuture<GatewayPushResult> dispatchLocalAsync(DispatchMessageReq req) {
                localCalls.incrementAndGet();
                return CompletableFuture.completedFuture(GatewayPushResult.delivered());
            }
        };

        LocalAwareGatewayPushTransport localAware =
                new LocalAwareGatewayPushTransport(remoteDelegate, () -> localHandler);
        DispatchMessageReq req = new DispatchMessageReq();
        req.setUserId("u1");

        List<GatewayPushResult> localBatch = localAware.pushDeliveryBatchAsync("node-local", List.of(req, req))
                .get(2, TimeUnit.SECONDS);
        assertEquals(2, localBatch.size());
        assertTrue(localBatch.get(0).isDelivered());
        assertEquals(2, localCalls.get());
        assertEquals(0, remoteCalls.get());

        assertTrue(localAware.pushDelivery("node-remote", req).isDelivered());
        assertEquals(1, remoteCalls.get());
    }

    private int startMockServer(AtomicReference<GatewayPushStatus> nextStatus) throws Exception {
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
                                GatewayPushFrame resp;
                                if (req.getFrameType() == GatewayPushFrameType.DELIVERY_BATCH_REQ.getCode()) {
                                    int count = req.getDeliveryBatch() == null ? 0 : req.getDeliveryBatch().size();
                                    List<GatewayPushFrame.BatchItemResult> items = new ArrayList<>(count);
                                    for (int i = 0; i < count; i++) {
                                        items.add(new GatewayPushFrame.BatchItemResult(nextStatus.get(), "mock"));
                                    }
                                    resp = GatewayPushFrame.deliveryBatchResponse(req.getRequestId(), items);
                                } else {
                                    resp = GatewayPushFrame.response(
                                            req.getRequestId(), nextStatus.get(), "mock");
                                }
                                ctx.writeAndFlush(Unpooled.wrappedBuffer(ProtoGatewayPushFrameMapper.toBytes(resp)));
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
