package com.cheeseocean.im.postoffice.server;

import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ConnectionState;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.proto.ProtoChatDeliveryAckCommand;
import com.cheeseocean.im.common.api.protocol.proto.ProtoChatReadCommand;
import com.cheeseocean.im.common.api.protocol.proto.ProtoClientEnvelope;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionContext;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.cheeseocean.im.postoffice.handler.MessageHandler;
import com.cheeseocean.im.postoffice.handler.MessageHandlerFactory;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.DefaultChannelId;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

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
        ServerProperties props = new ServerProperties();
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
        MessageHandlerFactory factory = mock(MessageHandlerFactory.class);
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

        WsServerHandler wsHandler = new WsServerHandler(manager, factory, executor, new ServerProperties());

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

    private static UserConnection authenticatedConnection() {
        UserConnection connection = new UserConnection();
        connection.setConnectionID("conn-iso-1");
        connection.setUserID("u1");
        connection.setDeviceId("dev-1");
        connection.setAuthenticated("ticket");
        ConnectionContext ctx = new ConnectionContext();
        ctx.setConnId("conn-iso-1");
        ctx.setUserId("u1");
        ctx.setState(ConnectionState.AUTHENTICATED);
        connection.setContext(ctx);
        return connection;
    }
}
