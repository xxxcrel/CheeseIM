package com.cheeseocean.im.postoffice.server;

import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ConnectionState;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ProtoEnvelopeMapper;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.protocol.proto.ProtoClientEnvelope;
import com.cheeseocean.im.common.core.i18n.DisplayMessageResolver;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.util.IdGenerator;
import com.cheeseocean.im.postoffice.config.PostOfficeProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.cheeseocean.im.postoffice.handler.GatewayErrorMapper;
import com.cheeseocean.im.postoffice.handler.MessageHandlerRegistry;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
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

    public WsServerHandler(
            ConnectionManager connectionManager,
            MessageHandlerRegistry messageHandlerRegistry,
            BusinessMessageExecutor businessMessageExecutor,
            PostOfficeProperties serverProperties) {
        super(connectionManager, messageHandlerRegistry, businessMessageExecutor,
                () -> serverProperties.getWebsocket().getAuthTimeoutSeconds());
    }

    @Override
    protected String protocolName() {
        return "WebSocket";
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        log.debug("event=ws_channel_active remote={}", ctx.channel().remoteAddress());
        try {
            if (!registerPendingChannel(ctx, null)) {
                return;
            }
        } catch (Exception e) {
            log.error("event=ws_channel_active_failed", SafeLogSanitizer.sanitizeThrowable(e));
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
        log.error("event=ws_channel_exception remote={}",
                ctx.channel().remoteAddress(), SafeLogSanitizer.sanitizeThrowable(cause));
        sendErrorResponse(ctx, null, GatewayErrorMapper.mapException(cause));
        ctx.close();
    }

    @Override
    protected ClientEnvelope decodeEnvelope(BinaryWebSocketFrame frame) {
        int length = 0;
        try {
            ByteBuf content = frame.content();
            byte[] payload = new byte[content.readableBytes()];
            length = payload.length;
            content.getBytes(content.readerIndex(), payload);
            return ProtoEnvelopeMapper.fromProto(ProtoClientEnvelope.parseFrom(payload));
        } catch (Exception e) {
            log.debug("event=ws_frame_parse_failed length={} exception={}",
                    length, SafeLogSanitizer.exceptionSummary(e));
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
                            "connId", connection.getConnectionId(),
                            "message", DisplayMessageResolver.defaultResolver().resolve(
                                    DisplayMessageResolver.KEY_GATEWAY_CONNECTED, "Connected"))));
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
                log.debug("event=ws_handshake_complete connectionId={} clientIp={} userAgent={}",
                        existing.getConnectionId(), existing.getClientIp(), userAgent);
                return;
            }
            registerPendingChannel(ctx, userAgent);
        } catch (Exception e) {
            log.error("event=ws_handshake_complete_failed", SafeLogSanitizer.sanitizeThrowable(e));
            ctx.close();
        }
    }

    private boolean registerPendingChannel(ChannelHandlerContext ctx, String userAgent) {
        String connectionId = IdGenerator.generateUUID();
        String clientIp = getClientIp(ctx);

        UserConnection connection = new UserConnection();
        connection.setConnectionId(connectionId);
        connection.setChannel(ctx.channel());
        connection.setClientIp(clientIp);
        connection.setUserAgent(userAgent);
        connection.setProtocol("WebSocket");
        connection.setState(ConnectionState.PENDING);

        if (!connectionManager.registerPendingConnection(connection)) {
            log.warn("event=ws_pending_register_failed connectionId={} remote={}",
                    connectionId, ctx.channel().remoteAddress());
            ctx.close();
            return false;
        }

        scheduleAuthTimeoutCheck(ctx, connection);
        log.debug("event=ws_pending_connection_registered connectionId={} clientIp={} userAgent={}",
                connectionId, clientIp, userAgent);
        return true;
    }
}
