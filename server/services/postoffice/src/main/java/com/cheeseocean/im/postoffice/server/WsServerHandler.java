package com.cheeseocean.im.postoffice.server;

import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ConnectionState;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ProtoEnvelopeMapper;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.protocol.proto.ProtoClientEnvelope;
import com.cheeseocean.im.common.core.util.IdGenerator;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionContext;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.cheeseocean.im.postoffice.handler.MessageHandlerFactory;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * WebSocket 网关入站处理器，负责握手完成建连及 Binary Frame Protobuf 编解码。
 *
 * @author xxxcrel
 */
@Component
@ChannelHandler.Sharable
public class WsServerHandler extends AbstractGatewayChannelHandler<BinaryWebSocketFrame> {

    @Autowired
    public WsServerHandler(
            ConnectionManager connectionManager,
            MessageHandlerFactory messageHandlerFactory,
            BusinessMessageExecutor businessMessageExecutor,
            ServerProperties serverProperties) {
        super(connectionManager, messageHandlerFactory, businessMessageExecutor,
                serverProperties.getWebsocket().getAuthTimeoutSeconds());
    }

    public WsServerHandler(
            ConnectionManager connectionManager,
            MessageHandlerFactory messageHandlerFactory,
            BusinessMessageExecutor businessMessageExecutor) {
        this(connectionManager, messageHandlerFactory, businessMessageExecutor, new ServerProperties());
    }

    @Override
    protected String protocolName() {
        return "WebSocket";
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        logger.debug("Channel active: {}", ctx.channel().remoteAddress());
        try {
            if (!registerPendingChannel(ctx, null)) {
                return;
            }
        } catch (Exception e) {
            logger.error("Failed to register pending WebSocket connection on channelActive", e);
            ctx.close();
            return;
        }
        super.channelActive(ctx);
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof WebSocketServerProtocolHandler.HandshakeComplete handshake) {
            handleHandshakeComplete(ctx, handshake);
            super.userEventTriggered(ctx, evt);
            return;
        }
        super.userEventTriggered(ctx, evt);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        logger.error("Exception caught in channel {}", ctx.channel().remoteAddress(), cause);
        sendErrorResponse(ctx, "system", "服务器内部错误");
        ctx.close();
    }

    @Override
    protected ClientEnvelope decodeEnvelope(BinaryWebSocketFrame frame) {
        try {
            ByteBuf content = frame.content();
            byte[] payload = new byte[content.readableBytes()];
            content.getBytes(content.readerIndex(), payload);
            return ProtoEnvelopeMapper.fromProto(ProtoClientEnvelope.parseFrom(payload));
        } catch (Exception e) {
            logger.error("Failed to parse websocket protobuf message", e);
            return null;
        }
    }

    @Override
    protected void writeEnvelope(ChannelHandlerContext ctx, ServerEnvelope envelope) {
        byte[] payload = ProtoEnvelopeMapper.toProto(envelope).toByteArray();
        ctx.writeAndFlush(new BinaryWebSocketFrame(ctx.alloc().buffer(payload.length).writeBytes(payload)));
    }

    @Override
    protected boolean handleProtocolCommand(
            ChannelHandlerContext ctx,
            UserConnection connection,
            ClientEnvelope envelope) {
        if (envelope.getCommand() == CommandType.CONNECT) {
            String requestId = envelope.getRequestId();
            sendMessage(ctx, ServerEnvelope.connect(
                    requestId == null || requestId.isBlank() ? "system" : requestId,
                    Map.of(
                            "connId", connection.getConnectionID(),
                            "message", "连接成功")));
            return true;
        }
        return false;
    }

    private void handleHandshakeComplete(
            ChannelHandlerContext ctx,
            WebSocketServerProtocolHandler.HandshakeComplete evt) {
        try {
            String userAgent = evt.requestHeaders().get("User-Agent");
            UserConnection existing = connectionManager.getConnectionByChannel(ctx.channel());
            if (existing != null) {
                existing.setUserAgent(userAgent);
                existing.updateLastActiveTime();
                logger.debug("WebSocket handshake complete: connectionID={}, clientIP={}, userAgent={}",
                        existing.getConnectionID(), existing.getClientIP(), userAgent);
                return;
            }
            registerPendingChannel(ctx, userAgent);
        } catch (Exception e) {
            logger.error("Failed to handle handshake complete", e);
            ctx.close();
        }
    }

    private boolean registerPendingChannel(ChannelHandlerContext ctx, String userAgent) {
        String connectionID = IdGenerator.generateUUID();
        String clientIP = getClientIP(ctx);

        UserConnection connection = new UserConnection();
        connection.setConnectionID(connectionID);
        connection.setChannel(ctx.channel());
        connection.setClientIP(clientIP);
        connection.setUserAgent(userAgent);
        connection.setProtocol("WebSocket");
        connection.setStatus(UserConnection.STATUS_CONNECTED);
        ConnectionContext connectionContext = new ConnectionContext();
        connectionContext.setConnId(connectionID);
        connectionContext.setConnectedAt(connection.getConnectTime());
        connectionContext.setLastHeartbeatAt(connection.getLastActiveTime());
        connectionContext.setRemoteIp(clientIP);
        connectionContext.setState(ConnectionState.PENDING);
        connection.setContext(connectionContext);

        if (!connectionManager.registerPendingConnection(connection)) {
            logger.warn("Failed to register pending connection: connectionID={}, remoteAddress={}",
                    connectionID, ctx.channel().remoteAddress());
            ctx.close();
            return false;
        }

        scheduleAuthTimeoutCheck(ctx, connection);
        logger.debug("WebSocket pending connection registered: connectionID={}, clientIP={}, userAgent={}",
                connectionID, clientIP, userAgent);
        return true;
    }
}
