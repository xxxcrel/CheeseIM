package com.cheeseocean.im.postoffice.server;

import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ConnectionState;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.protocol.proto.ProtoClientEnvelope;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.postoffice.config.NodeIdentityProvider;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionContext;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.cheeseocean.im.postoffice.handler.MessageHandler;
import com.cheeseocean.im.postoffice.handler.MessageHandlerFactory;
import com.cheeseocean.im.postoffice.login.LoginLease;
import com.cheeseocean.im.postoffice.login.LoginLeaseClaim;
import com.cheeseocean.im.postoffice.login.LoginLeaseRenewal;
import com.cheeseocean.im.postoffice.login.LoginLeaseStore;
import com.cheeseocean.im.postoffice.service.OnlineRouteService;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalEventLoopGroup;
import io.netty.channel.local.LocalServerChannel;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * R25 生命周期隔离、远端清理防误删与出站响应背压回归测试。
 */
class GatewayLifecycleAndBackpressureTest {

    @Test
    void blockedRedisOnChannelInactiveMustNotBlockEventLoopForOtherConnections() throws Exception {
        CountDownLatch unregisterEntered = new CountDownLatch(1);
        CountDownLatch releaseRedis = new CountDownLatch(1);
        OnlineRouteService blockingRoutes = new OnlineRouteService() {
            @Override
            public void register(RouteSnapshot snapshot) {
            }

            @Override
            public void refresh(String userId, String deviceId, long heartbeatAt) {
            }

            @Override
            public void unregister(String userId, String deviceId, String connectionId) {
                if ("conn-a".equals(connectionId)) {
                    unregisterEntered.countDown();
                    try {
                        releaseRedis.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }

            @Override
            public List<RouteSnapshot> findByUser(String userId) {
                return List.of();
            }

            @Override
            public List<RouteSnapshot> findBySession(String sessionId) {
                return List.of();
            }
        };

        ServerProperties props = new ServerProperties();
        props.getConnection().setCleanupThreads(1);
        props.getConnection().setCleanupQueueCapacity(4);
        ConnectionManager manager = new ConnectionManager(
                providerOf(blockingRoutes),
                providerOf(null),
                nodeIdentity("node-1"),
                props,
                providerOf(null),
                providerOf(null));
        BusinessMessageExecutor businessExecutor = new BusinessMessageExecutor(props);
        MessageHandlerFactory factory = mock(MessageHandlerFactory.class);
        MessageHandler echoHandler = mock(MessageHandler.class);
        when(factory.getHandler(CommandType.CHAT_SEND)).thenReturn(echoHandler);
        when(echoHandler.handle(any(), any())).thenAnswer(inv -> {
            ClientEnvelope req = inv.getArgument(1);
            return MessageHandler.HandleResult.success(ServerEnvelope.chatSendAck(req.getRequestId(), Map.of("ok", true)));
        });
        TcpServerHandler tcpHandler = new TcpServerHandler(manager, factory, businessExecutor, props);

        EventLoopGroup sharedGroup = new LocalEventLoopGroup(1);
        LocalAddress address = new LocalAddress("r25-eventloop-" + UUID.randomUUID());
        CountDownLatch clientBReceived = new CountDownLatch(1);
        AtomicReference<ServerEnvelope> clientBResponse = new AtomicReference<>();
        Channel serverChannel = null;
        Channel clientA = null;
        Channel clientB = null;
        try {
            AtomicReference<Channel> serverConnA = new AtomicReference<>();
            AtomicReference<Channel> serverConnB = new AtomicReference<>();
            AtomicInteger acceptedCount = new AtomicInteger();
            CountDownLatch bothAccepted = new CountDownLatch(2);

            serverChannel = new ServerBootstrap()
                    .group(sharedGroup)
                    .channel(LocalServerChannel.class)
                    .childHandler(new ChannelInitializer<LocalChannel>() {
                        @Override
                        protected void initChannel(LocalChannel ch) {
                            ch.pipeline().addLast(new OutboundBackpressureHandler(), tcpHandler);
                            if (acceptedCount.incrementAndGet() == 1) {
                                serverConnA.set(ch);
                            } else {
                                serverConnB.set(ch);
                            }
                            bothAccepted.countDown();
                        }
                    })
                    .bind(address)
                    .sync()
                    .channel();

            clientA = new Bootstrap()
                    .group(sharedGroup)
                    .channel(LocalChannel.class)
                    .handler(new ChannelInitializer<LocalChannel>() {
                        @Override
                        protected void initChannel(LocalChannel ch) {
                        }
                    })
                    .connect(address)
                    .sync()
                    .channel();

            clientB = new Bootstrap()
                    .group(sharedGroup)
                    .channel(LocalChannel.class)
                    .handler(new ChannelInitializer<LocalChannel>() {
                        @Override
                        protected void initChannel(LocalChannel ch) {
                            ch.pipeline().addLast(new io.netty.channel.SimpleChannelInboundHandler<ServerEnvelope>() {
                                @Override
                                protected void channelRead0(io.netty.channel.ChannelHandlerContext ctx, ServerEnvelope msg) {
                                    if ("req-b-1".equals(msg.getRequestId())) {
                                        clientBResponse.set(msg);
                                        clientBReceived.countDown();
                                    }
                                }
                            });
                        }
                    })
                    .connect(address)
                    .sync()
                    .channel();

            assertTrue(bothAccepted.await(3, TimeUnit.SECONDS));
            UserConnection connA = manager.getConnectionByChannel(serverConnA.get());
            assertNotNull(connA);
            manager.removeConnection(connA.getConnectionID());
            UserConnection boundA = authenticatedConnection(manager, serverConnA.get(), "conn-a", "user-a", "dev-a", "sess-a");
            assertNotNull(boundA);

            UserConnection connB = manager.getConnectionByChannel(serverConnB.get());
            assertNotNull(connB);
            manager.removeConnection(connB.getConnectionID());
            UserConnection boundB = authenticatedConnection(manager, serverConnB.get(), "conn-b", "user-b", "dev-b", "sess-b");
            assertNotNull(boundB);

            clientA.close().sync();
            assertTrue(unregisterEntered.await(3, TimeUnit.SECONDS));
            assertNull(manager.getConnection("conn-a"));
            assertEquals(1, manager.getTotalConnectionCount());

            ClientEnvelope req = new ClientEnvelope();
            req.setCommand(CommandType.CHAT_SEND);
            req.setRequestId("req-b-1");
            clientB.writeAndFlush(req).sync();

            assertTrue(clientBReceived.await(2, TimeUnit.SECONDS));
            assertNotNull(clientBResponse.get());
            assertEquals("req-b-1", clientBResponse.get().getRequestId());
        } finally {
            releaseRedis.countDown();
            if (clientA != null) {
                clientA.close();
            }
            if (clientB != null) {
                clientB.close();
            }
            if (serverChannel != null) {
                serverChannel.close();
            }
            sharedGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
            businessExecutor.shutdown();
            manager.destroy();
        }
    }

    @Test
    void cleanupPoolOverflowUnderBlockedRedisMustReleaseLocalCapacityImmediately() throws Exception {
        CountDownLatch workerBlocked = new CountDownLatch(1);
        CountDownLatch releaseRedis = new CountDownLatch(1);
        OnlineRouteService blockingRoutes = new OnlineRouteService() {
            @Override
            public void register(RouteSnapshot snapshot) {
            }

            @Override
            public void refresh(String userId, String deviceId, long heartbeatAt) {
            }

            @Override
            public void unregister(String userId, String deviceId, String connectionId) {
                workerBlocked.countDown();
                try {
                    releaseRedis.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }

            @Override
            public List<RouteSnapshot> findByUser(String userId) {
                return List.of();
            }

            @Override
            public List<RouteSnapshot> findBySession(String sessionId) {
                return List.of();
            }
        };

        ServerProperties props = new ServerProperties();
        props.getConnection().setMaxConnections(3);
        props.getConnection().setCleanupThreads(1);
        props.getConnection().setCleanupQueueCapacity(1);
        ConnectionManager manager = new ConnectionManager(
                providerOf(blockingRoutes),
                providerOf(null),
                nodeIdentity("node-1"),
                props,
                providerOf(null),
                providerOf(null));
        EmbeddedChannel ch1 = new EmbeddedChannel();
        EmbeddedChannel ch2 = new EmbeddedChannel();
        EmbeddedChannel ch3 = new EmbeddedChannel();
        EmbeddedChannel ch4 = new EmbeddedChannel();
        try {
            authenticatedConnection(manager, ch1, "conn-1", "u1", "d1", "s1");
            authenticatedConnection(manager, ch2, "conn-2", "u2", "d2", "s2");
            authenticatedConnection(manager, ch3, "conn-3", "u3", "d3", "s3");
            assertEquals(3, manager.getTotalConnectionCount());

            manager.removeConnectionByChannelAsync(ch1);
            assertTrue(workerBlocked.await(2, TimeUnit.SECONDS));
            manager.removeConnectionByChannelAsync(ch2);
            manager.removeConnectionByChannelAsync(ch3);

            assertEquals(0, manager.getTotalConnectionCount());
            assertEquals(0, manager.getOnlineUserCount());
            assertNull(manager.getConnection("conn-3"));

            UserConnection ch4Conn = authenticatedConnection(manager, ch4, "conn-4", "u4", "d4", "s4");
            assertNotNull(ch4Conn);
            assertEquals(1, manager.getTotalConnectionCount());
        } finally {
            releaseRedis.countDown();
            ch1.finishAndReleaseAll();
            ch2.finishAndReleaseAll();
            ch3.finishAndReleaseAll();
            ch4.finishAndReleaseAll();
            manager.destroy();
        }
    }

    @Test
    void staleRemoteCleanupMustNotDeleteNewRouteOrNewGenerationLease() throws Exception {
        CountDownLatch oldUnregisterStarted = new CountDownLatch(1);
        CountDownLatch proceedOldCleanup = new CountDownLatch(1);
        CountDownLatch oldReleaseFinished = new CountDownLatch(1);

        Map<String, RouteSnapshot> userRoutes = new ConcurrentHashMap<>();
        Map<String, LoginLease> activeLeases = new ConcurrentHashMap<>();
        AtomicLong genSeq = new AtomicLong(0);

        OnlineRouteService guardedRoutes = new OnlineRouteService() {
            @Override
            public void register(RouteSnapshot snapshot) {
                userRoutes.put(snapshot.getUserId() + ":" + snapshot.getDeviceId(), snapshot);
            }

            @Override
            public void refresh(String userId, String deviceId, long heartbeatAt) {
            }

            @Override
            public void unregister(String userId, String deviceId, String connectionId) {
                if ("conn-old".equals(connectionId)) {
                    oldUnregisterStarted.countDown();
                    try {
                        proceedOldCleanup.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                String key = userId + ":" + deviceId;
                userRoutes.computeIfPresent(key, (k, existing) ->
                        connectionId.equals(existing.getConnectionId()) ? null : existing);
            }

            @Override
            public List<RouteSnapshot> findByUser(String userId) {
                return userRoutes.values().stream().filter(r -> userId.equals(r.getUserId())).toList();
            }

            @Override
            public List<RouteSnapshot> findBySession(String sessionId) {
                return List.of();
            }
        };

        LoginLeaseStore guardedLeases = mock(LoginLeaseStore.class);
        when(guardedLeases.claim(any(), any(), anyInt())).thenAnswer(inv -> {
            LoginLease lease = inv.getArgument(0);
            long gen = genSeq.incrementAndGet();
            LoginLease stored = new LoginLease(
                    lease.tenantId(), lease.userId(), lease.connectionId(), gen,
                    lease.gatewayNode(), lease.deviceId(), lease.platformId(),
                    lease.platformClass(), lease.sessionId(), lease.expireAt());
            activeLeases.put(lease.userId() + ":" + lease.deviceId(), stored);
            return new LoginLeaseClaim(LoginLeaseClaim.Status.ACCEPTED, gen, List.of());
        });
        doAnswer(inv -> {
            LoginLeaseRenewal renewal = inv.getArgument(0);
            activeLeases.entrySet().removeIf(entry ->
                    entry.getValue().connectionId().equals(renewal.connectionId())
                            && entry.getValue().generation() == renewal.generation());
            if ("conn-old".equals(renewal.connectionId())) {
                oldReleaseFinished.countDown();
            }
            return null;
        }).when(guardedLeases).release(any(LoginLeaseRenewal.class));

        ServerProperties props = new ServerProperties();
        props.getLoginLease().setEnforce(true);
        props.getConnection().setCleanupThreads(2);
        ConnectionManager manager = new ConnectionManager(
                providerOf(guardedRoutes),
                providerOf(null),
                nodeIdentity("node-1"),
                props,
                providerOf(guardedLeases),
                providerOf(null));
        EmbeddedChannel oldCh = new EmbeddedChannel();
        EmbeddedChannel newCh = new EmbeddedChannel();
        try {
            UserConnection oldConn = authenticatedConnection(manager, oldCh, "conn-old", "u1", "ios-1", "sess-1");
            assertEquals(1L, oldConn.getLoginLeaseGeneration());

            manager.removeConnectionByChannelAsync(oldCh);
            assertTrue(oldUnregisterStarted.await(2, TimeUnit.SECONDS));

            UserConnection newConn = authenticatedConnection(manager, newCh, "conn-new", "u1", "ios-1", "sess-2");
            assertNotNull(newConn);
            assertEquals(2L, newConn.getLoginLeaseGeneration());

            proceedOldCleanup.countDown();
            assertTrue(oldReleaseFinished.await(2, TimeUnit.SECONDS));

            RouteSnapshot currentRoute = userRoutes.get("u1:ios-1");
            assertNotNull(currentRoute);
            assertEquals("conn-new", currentRoute.getConnectionId());
            LoginLease currentLease = activeLeases.get("u1:ios-1");
            assertNotNull(currentLease);
            assertEquals("conn-new", currentLease.connectionId());
            assertEquals(2L, currentLease.generation());
        } finally {
            proceedOldCleanup.countDown();
            oldCh.finishAndReleaseAll();
            newCh.finishAndReleaseAll();
            manager.destroy();
        }
    }

    @Test
    void unwritableTcpAndWsChannelsRejectResponsesReleaseBuffersAndCloseConsistently() throws Exception {
        ServerProperties props = new ServerProperties();
        props.getBusiness().setThreads(1);
        props.getBusiness().setQueueCapacity(1);
        ConnectionManager manager = new ConnectionManager(
                providerOf(null),
                providerOf(null),
                nodeIdentity("node-1"),
                props,
                providerOf(null),
                providerOf(null));
        BusinessMessageExecutor businessExecutor = new BusinessMessageExecutor(props);
        MessageHandlerFactory factory = mock(MessageHandlerFactory.class);
        MessageHandler handler = mock(MessageHandler.class);
        CountDownLatch handlerEntered = new CountDownLatch(1);
        CountDownLatch releaseHandler = new CountDownLatch(1);
        when(factory.getHandler(CommandType.CHAT_SEND)).thenReturn(handler);
        when(handler.handle(any(), any())).thenAnswer(inv -> {
            ClientEnvelope req = inv.getArgument(1);
            if ("slow-req".equals(req.getRequestId())) {
                handlerEntered.countDown();
                releaseHandler.await(3, TimeUnit.SECONDS);
            }
            return MessageHandler.HandleResult.success(ServerEnvelope.chatSendAck(req.getRequestId(), Map.of("ok", true)));
        });

        TcpServerHandler tcpHandler = new TcpServerHandler(manager, factory, businessExecutor, props);
        WsServerHandler wsHandler = new WsServerHandler(manager, factory, businessExecutor, props);

        EmbeddedChannel tcpWritable = new EmbeddedChannel(new OutboundBackpressureHandler(), tcpHandler);
        EmbeddedChannel tcpUnwritable = new EmbeddedChannel(new OutboundBackpressureHandler(), tcpHandler);
        EmbeddedChannel wsUnwritable = new EmbeddedChannel(new OutboundBackpressureHandler(), wsHandler);
        EmbeddedChannel deliveryUnwritable = new EmbeddedChannel(new OutboundBackpressureHandler());
        try {
            tcpWritable.readOutbound();
            tcpUnwritable.readOutbound();

            UserConnection writableConn = authenticatedConnection(manager, tcpWritable, "tcp-ok", "u-ok", "d-ok", "s-ok");
            ChannelFuture okFuture = manager.writeMessageToConnection(
                    writableConn, ServerEnvelope.chatSendAck("ok-1", Map.of("ok", true)));
            assertNotNull(okFuture);
            assertTrue(okFuture.isSuccess());
            assertNotNull(tcpWritable.readOutbound());
            assertTrue(tcpWritable.isActive());

            UserConnection slowConn = authenticatedConnection(manager, tcpUnwritable, "tcp-slow", "u-slow", "d-slow", "s-slow");
            assertNotNull(slowConn);
            ClientEnvelope slowReq = new ClientEnvelope();
            slowReq.setCommand(CommandType.CHAT_SEND);
            slowReq.setRequestId("slow-req");
            tcpUnwritable.writeInbound(slowReq);
            assertTrue(handlerEntered.await(2, TimeUnit.SECONDS));
            tcpUnwritable.unsafe().outboundBuffer().setUserDefinedWritability(1, false);
            releaseHandler.countDown();

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (tcpUnwritable.isActive() && System.nanoTime() < deadline) {
                tcpUnwritable.runPendingTasks();
                Thread.sleep(10);
            }
            assertFalse(tcpUnwritable.isActive());
            assertNull(tcpUnwritable.readOutbound());

            UserConnection wsConn = authenticatedConnection(manager, wsUnwritable, "ws-slow", "u-ws", "d-ws", "s-ws");
            assertNotNull(wsConn);
            wsUnwritable.unsafe().outboundBuffer().setUserDefinedWritability(1, false);
            byte[] bytes = ProtoClientEnvelope.newBuilder()
                    .setCommand(CommandType.CHAT_SEND.getCode())
                    .setRequestId("ws-req-1")
                    .build()
                    .toByteArray();
            BinaryWebSocketFrame inFrame = new BinaryWebSocketFrame(Unpooled.wrappedBuffer(bytes));
            wsUnwritable.writeInbound(inFrame);
            wsUnwritable.runPendingTasks();
            assertEquals(0, inFrame.refCnt());
            assertFalse(wsUnwritable.isActive());
            assertNull(wsUnwritable.readOutbound());

            UserConnection deliveryConn = authenticatedConnection(
                    manager, deliveryUnwritable, "deliv-slow", "u-deliv", "d-deliv", "s-deliv");
            deliveryUnwritable.unsafe().outboundBuffer().setUserDefinedWritability(1, false);
            ChannelFuture rejectedFuture = manager.writeMessageToConnection(
                    deliveryConn, ServerEnvelope.chatSendAck("push-1", Map.of("ok", true)));
            deliveryUnwritable.runPendingTasks();
            assertNull(rejectedFuture);
            assertFalse(deliveryUnwritable.isActive());
            assertNull(deliveryUnwritable.readOutbound());
        } finally {
            releaseHandler.countDown();
            tcpWritable.finishAndReleaseAll();
            tcpUnwritable.finishAndReleaseAll();
            wsUnwritable.finishAndReleaseAll();
            deliveryUnwritable.finishAndReleaseAll();
            businessExecutor.shutdown();
            manager.destroy();
        }
    }

    private static NodeIdentityProvider nodeIdentity(String nodeId) {
        NodeIdentityProvider provider = mock(NodeIdentityProvider.class);
        when(provider.getNodeId()).thenReturn(nodeId);
        return provider;
    }

    private static UserConnection authenticatedConnection(
            ConnectionManager manager,
            Channel channel,
            String connId,
            String userId,
            String deviceId,
            String sessionId) {
        UserConnection conn = new UserConnection();
        conn.setConnectionID(connId);
        conn.setChannel(channel);
        conn.setProtocol("TCP");
        conn.setStatus(UserConnection.STATUS_CONNECTED);
        ConnectionContext ctx = new ConnectionContext();
        ctx.setConnId(connId);
        ctx.setState(ConnectionState.PENDING);
        conn.setContext(ctx);
        assertTrue(manager.registerPendingConnection(conn));

        SessionPrincipal principal = new SessionPrincipal();
        principal.setTenantId("default");
        principal.setUserId(userId);
        principal.setDeviceId(deviceId);
        principal.setSessionId(sessionId);
        principal.setPlatform("ios");
        principal.setTokenVersion(1L);
        assertTrue(manager.addConnection(conn, principal));
        return conn;
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> providerOf(T instance) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(instance);
        return provider;
    }
}
