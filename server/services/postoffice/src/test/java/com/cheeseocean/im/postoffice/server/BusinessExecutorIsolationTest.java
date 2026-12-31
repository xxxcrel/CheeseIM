package com.cheeseocean.im.postoffice.server;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ConnectionState;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.proto.ProtoAuthRequest;
import com.cheeseocean.im.common.api.protocol.proto.ProtoChatDeliveryAckCommand;
import com.cheeseocean.im.common.api.protocol.proto.ProtoChatReadCommand;
import com.cheeseocean.im.common.api.protocol.proto.ProtoClientEnvelope;
import com.cheeseocean.im.common.api.protocol.proto.ProtoMessage;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.postoffice.config.PostOfficeProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.cheeseocean.im.postoffice.handler.AsyncMessageHandler;
import com.cheeseocean.im.postoffice.handler.MessageHandler;
import com.cheeseocean.im.postoffice.handler.MessageHandlerRegistry;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.DefaultChannelId;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.util.concurrent.EventExecutor;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证送达/已读/输入态命令与 CHAT_SEND 有序分片池隔离，防止同步状态 RPC 造成队头阻塞。
 *
 * @author xxxcrel
 */
class BusinessExecutorIsolationTest {

    @Test
    void blockingStatusCommandShouldNotHeadOfLineBlockChatSendOnSameChannel() throws Exception {
        PostOfficeProperties props = new PostOfficeProperties();
        props.getBusiness().setThreads(1);
        props.getBusiness().setQueueCapacity(16);
        props.getBusiness().setStatusThreads(2);
        props.getBusiness().setStatusQueueCapacity(16);

        BusinessMessageExecutor executor = new BusinessMessageExecutor(props);
        try {
            Channel channel = mock(Channel.class);
            when(channel.id()).thenReturn(DefaultChannelId.newInstance());

            CountDownLatch statusStarted = new CountDownLatch(1);
            CountDownLatch releaseStatus = new CountDownLatch(1);
            CountDownLatch sendFinished = new CountDownLatch(1);
            AtomicReference<String> statusThread = new AtomicReference<>();
            AtomicReference<String> sendThread = new AtomicReference<>();

            assertTrue(executor.submitAuxiliary(channel, () -> {
                statusThread.set(Thread.currentThread().getName());
                statusStarted.countDown();
                try {
                    releaseStatus.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertTrue(statusStarted.await(2, TimeUnit.SECONDS));

            // 同连接在单分片配置下提交 CHAT_SEND，不应被正在阻塞的 status 任务卡住。
            assertTrue(executor.submit(channel, () -> {
                sendThread.set(Thread.currentThread().getName());
                sendFinished.countDown();
            }));

            assertTrue(sendFinished.await(2, TimeUnit.SECONDS), "CHAT_SEND 不应被状态命令阻塞");
            assertTrue(statusThread.get().startsWith("postoffice-status-"));
            assertTrue(sendThread.get().startsWith("postoffice-business-"));
            releaseStatus.countDown();
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void gatewayHandlerShouldRouteDeliveryAndReadToAuxiliaryExecutor() throws Exception {
        ConnectionManager manager = mock(ConnectionManager.class);
        MessageHandlerRegistry factory = mock(MessageHandlerRegistry.class);
        BusinessMessageExecutor executor = mock(BusinessMessageExecutor.class);
        MessageHandler deliveryHandler = mock(MessageHandler.class);
        MessageHandler readHandler = mock(MessageHandler.class);
        when(factory.getHandler(CommandType.CHAT_DELIVERY)).thenReturn(deliveryHandler);
        when(factory.getHandler(CommandType.CHAT_READ)).thenReturn(readHandler);
        when(deliveryHandler.handle(any(UserConnection.class), any(ClientEnvelope.class)))
                .thenReturn(MessageHandler.HandleResult.success());
        when(readHandler.handle(any(UserConnection.class), any(ClientEnvelope.class)))
                .thenReturn(MessageHandler.HandleResult.success());
        when(executor.submitAuxiliary(any(Channel.class), any(Runnable.class))).thenAnswer(inv -> {
            inv.<Runnable>getArgument(1).run();
            return true;
        });

        Channel channel = mock(Channel.class);
        ChannelHandlerContext ctx = mock(ChannelHandlerContext.class);
        when(ctx.channel()).thenReturn(channel);
        when(channel.isActive()).thenReturn(true);
        when(channel.isWritable()).thenReturn(true);
        when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 5147));
        when(manager.getConnectionByChannel(channel)).thenReturn(authenticatedConnection());

        WsServerHandler wsHandler = new WsServerHandler(manager, factory, executor, new PostOfficeProperties());

        byte[] deliveryBytes = ProtoClientEnvelope.newBuilder()
                .setCommand(CommandType.CHAT_DELIVERY.getCode())
                .setRequestId("del-1")
                .setChatDeliveryAck(ProtoChatDeliveryAckCommand.newBuilder()
                        .setConversationId("s:u1:u2")
                        .setMaxDeliveredSeq(10)
                        .setDeviceId("dev-1")
                        .setOpId("op-1"))
                .build().toByteArray();
        byte[] readBytes = ProtoClientEnvelope.newBuilder()
                .setCommand(CommandType.CHAT_READ.getCode())
                .setRequestId("read-1")
                .setChatRead(ProtoChatReadCommand.newBuilder()
                        .setConversationId("s:u1:u2")
                        .setReadSeq(10)
                        .setDeviceId("dev-1")
                        .setOpId("op-2"))
                .build().toByteArray();

        wsHandler.channelRead0(ctx, new BinaryWebSocketFrame(Unpooled.wrappedBuffer(deliveryBytes)));
        wsHandler.channelRead0(ctx, new BinaryWebSocketFrame(Unpooled.wrappedBuffer(readBytes)));

        verify(executor, times(2)).submitAuxiliary(any(Channel.class), any(Runnable.class));
        verify(executor, never()).submit(any(Channel.class), any(Runnable.class));
        verify(deliveryHandler, times(1)).handle(any(UserConnection.class), any(ClientEnvelope.class));
        verify(readHandler, times(1)).handle(any(UserConnection.class), any(ClientEnvelope.class));
    }

    @Test
    void gatewayHandlerShouldExecuteAsyncStatusHandlerWithoutBlockingAuxiliaryExecutor() throws Exception {
        ConnectionManager manager = mock(ConnectionManager.class);
        MessageHandlerRegistry factory = mock(MessageHandlerRegistry.class);
        BusinessMessageExecutor executor = mock(BusinessMessageExecutor.class);
        AsyncMessageHandler asyncDelivery = mock(AsyncMessageHandler.class);
        CompletableFuture<MessageHandler.HandleResult> pending = new CompletableFuture<>();
        when(factory.getHandler(CommandType.CHAT_DELIVERY)).thenReturn(asyncDelivery);
        when(asyncDelivery.handleAsync(any(UserConnection.class), any(ClientEnvelope.class))).thenReturn(pending);
        when(executor.submitAuxiliary(any(Channel.class), any(Runnable.class))).thenAnswer(inv -> {
            inv.<Runnable>getArgument(1).run();
            return true;
        });

        Channel channel = mock(Channel.class);
        ChannelHandlerContext ctx = mock(ChannelHandlerContext.class);
        EventExecutor eventExecutor = mock(EventExecutor.class);
        when(ctx.channel()).thenReturn(channel);
        when(ctx.executor()).thenReturn(eventExecutor);
        when(ctx.alloc()).thenReturn(io.netty.buffer.ByteBufAllocator.DEFAULT);
        when(eventExecutor.inEventLoop()).thenReturn(false);
        org.mockito.Mockito.doAnswer(inv -> {
            inv.<Runnable>getArgument(0).run();
            return null;
        }).when(eventExecutor).execute(any(Runnable.class));
        when(channel.isActive()).thenReturn(true);
        when(channel.isWritable()).thenReturn(true);
        when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 5147));
        when(manager.getConnectionByChannel(channel)).thenReturn(authenticatedConnection());

        WsServerHandler wsHandler = new WsServerHandler(manager, factory, executor, new PostOfficeProperties());
        byte[] deliveryBytes = ProtoClientEnvelope.newBuilder()
                .setCommand(CommandType.CHAT_DELIVERY.getCode())
                .setRequestId("del-async-1")
                .setChatDeliveryAck(ProtoChatDeliveryAckCommand.newBuilder()
                        .setConversationId("s:u1:u2")
                        .setMaxDeliveredSeq(10)
                        .setDeviceId("dev-1")
                        .setOpId("op-async-1"))
                .build().toByteArray();

        wsHandler.channelRead0(ctx, new BinaryWebSocketFrame(Unpooled.wrappedBuffer(deliveryBytes)));

        verify(executor, times(1)).submitAuxiliary(any(Channel.class), any(Runnable.class));
        verify(asyncDelivery, times(1)).handleAsync(any(UserConnection.class), any(ClientEnvelope.class));
        verify(asyncDelivery, never()).handle(any(UserConnection.class), any(ClientEnvelope.class));
        verify(eventExecutor, never()).execute(any(Runnable.class));

        pending.complete(MessageHandler.HandleResult.success());
        verify(eventExecutor, times(1)).execute(any(Runnable.class));
    }

    @Test
    void businessExecutorShouldExposeStatusAndAuthQueueGauges() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Metrics.addRegistry(registry);

        PostOfficeProperties props = new PostOfficeProperties();
        props.getBusiness().setThreads(2);
        props.getBusiness().setQueueCapacity(10);
        props.getBusiness().setStatusThreads(1);
        props.getBusiness().setStatusQueueCapacity(4);
        props.getBusiness().setAuthThreads(1);
        props.getBusiness().setAuthQueueCapacity(3);

        BusinessMessageExecutor executor = new BusinessMessageExecutor(props);
        CountDownLatch statusStarted = new CountDownLatch(1);
        CountDownLatch authStarted = new CountDownLatch(1);
        CountDownLatch releaseWorkers = new CountDownLatch(1);
        try {
            Channel channel = mock(Channel.class);
            when(channel.id()).thenReturn(DefaultChannelId.newInstance());

            assertTrue(executor.submitAuxiliary(channel, () -> {
                statusStarted.countDown();
                try {
                    releaseWorkers.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertTrue(statusStarted.await(2, TimeUnit.SECONDS));
            assertTrue(executor.submitAuxiliary(channel, () -> {}));

            assertTrue(executor.submitAuth(channel, () -> {
                authStarted.countDown();
                try {
                    releaseWorkers.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertTrue(authStarted.await(2, TimeUnit.SECONDS));
            assertTrue(executor.submitAuth(channel, () -> {}));
            assertTrue(executor.submitAuth(channel, () -> {}));

            assertEquals(1, executor.statusQueued());
            assertEquals(4, executor.statusCapacity());
            assertEquals(2, executor.authQueued());
            assertEquals(3, executor.authCapacity());

            assertEquals(1.0, registry.get("cheeseim.gateway.business_executor.queue")
                    .tag("stat", "status_queued").gauge().value());
            assertEquals(4.0, registry.get("cheeseim.gateway.business_executor.queue")
                    .tag("stat", "status_capacity").gauge().value());
            assertEquals(2.0, registry.get("cheeseim.gateway.business_executor.queue")
                    .tag("stat", "auth_queued").gauge().value());
            assertEquals(3.0, registry.get("cheeseim.gateway.business_executor.queue")
                    .tag("stat", "auth_capacity").gauge().value());
            assertEquals(10.0, registry.get("cheeseim.gateway.business_executor.queue")
                    .tag("stat", "capacity").gauge().value());

            AtomicInteger directMem = new AtomicInteger(1024);
            AtomicInteger heapMem = new AtomicInteger(2048);
            registerEphemeralNettyGauges(directMem, heapMem);
            for (int i = 0; i < 3; i++) {
                System.gc();
            }
            assertFalse(Double.isNaN(registry.get("cheeseim.gateway.business_executor.queue")
                    .tag("stat", "status_queued").gauge().value()));
            assertEquals(1024.0, registry.get("cheeseim.netty.memory.used.bytes")
                    .tag("area", "direct").gauge().value());
            assertEquals(2048.0, registry.get("cheeseim.netty.memory.used.bytes")
                    .tag("area", "heap").gauge().value());
        } finally {
            releaseWorkers.countDown();
            executor.shutdown();
            Metrics.removeRegistry(registry);
            registry.close();
        }
    }

    private static void registerEphemeralNettyGauges(AtomicInteger directMem, AtomicInteger heapMem) {
        ImMetrics.registerNettyMemoryGauges(directMem::get, heapMem::get);
    }

    @Test
    void gatewayHandlerShouldLogDistinctQueueFullEventsByExecutorPool() throws Exception {
        Logger logger = (Logger) CommonLoggers.POSTOFFICE;
        Level originalLevel = logger.getLevel();
        logger.setLevel(Level.WARN);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        try {
            ConnectionManager manager = mock(ConnectionManager.class);
            MessageHandlerRegistry registry = mock(MessageHandlerRegistry.class);
            BusinessMessageExecutor executor = mock(BusinessMessageExecutor.class);
            when(executor.submitAuth(any(Channel.class), any(Runnable.class))).thenReturn(false);
            when(executor.submitAuxiliary(any(Channel.class), any(Runnable.class))).thenReturn(false);
            when(executor.submit(any(Channel.class), any(Runnable.class))).thenReturn(false);

            Channel channel = mock(Channel.class);
            ChannelHandlerContext ctx = mock(ChannelHandlerContext.class);
            when(ctx.channel()).thenReturn(channel);
            when(channel.isActive()).thenReturn(true);
            when(channel.isWritable()).thenReturn(true);
            when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 5147));
            when(manager.getConnectionByChannel(channel)).thenReturn(authenticatedConnection());

            WsServerHandler wsHandler = new WsServerHandler(manager, registry, executor, new PostOfficeProperties());

            byte[] authBytes = ProtoClientEnvelope.newBuilder()
                    .setCommand(CommandType.AUTH.getCode())
                    .setRequestId("auth-full-1")
                    .setAuth(ProtoAuthRequest.newBuilder().setToken("t"))
                    .build().toByteArray();
            byte[] deliveryBytes = ProtoClientEnvelope.newBuilder()
                    .setCommand(CommandType.CHAT_DELIVERY.getCode())
                    .setRequestId("status-full-1")
                    .setChatDeliveryAck(ProtoChatDeliveryAckCommand.newBuilder()
                            .setConversationId("s:u1:u2")
                            .setMaxDeliveredSeq(1))
                    .build().toByteArray();
            byte[] sendBytes = ProtoClientEnvelope.newBuilder()
                    .setCommand(CommandType.CHAT_SEND.getCode())
                    .setRequestId("biz-full-1")
                    .setChatMessage(ProtoMessage.newBuilder().setClientMsgId("c1"))
                    .build().toByteArray();

            wsHandler.channelRead0(ctx, new BinaryWebSocketFrame(Unpooled.wrappedBuffer(authBytes)));
            wsHandler.channelRead0(ctx, new BinaryWebSocketFrame(Unpooled.wrappedBuffer(deliveryBytes)));
            wsHandler.channelRead0(ctx, new BinaryWebSocketFrame(Unpooled.wrappedBuffer(sendBytes)));

            assertTrue(appender.list.stream().anyMatch(e ->
                    e.getFormattedMessage().contains("event=auth_queue_full")
                            && e.getFormattedMessage().contains("command=AUTH")));
            assertTrue(appender.list.stream().anyMatch(e ->
                    e.getFormattedMessage().contains("event=status_queue_full")
                            && e.getFormattedMessage().contains("command=CHAT_DELIVERY")));
            assertTrue(appender.list.stream().anyMatch(e ->
                    e.getFormattedMessage().contains("event=business_queue_full")
                            && e.getFormattedMessage().contains("command=CHAT_SEND")));
            assertFalse(appender.list.stream().anyMatch(e ->
                    e.getFormattedMessage().contains("event=business_queue_full")
                            && e.getFormattedMessage().contains("command=CHAT_DELIVERY")));
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(originalLevel);
        }
    }

    private static UserConnection authenticatedConnection() {
        UserConnection connection = new UserConnection();
        connection.setConnectionId("conn-iso-1");
        connection.setUserId("u1");
        connection.setDeviceId("dev-1");
        connection.markAuthenticated();
        connection.setUserId("u1");
        connection.setState(ConnectionState.AUTHENTICATED);
        return connection;
    }
}
