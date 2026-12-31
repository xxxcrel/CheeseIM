package com.cheeseocean.im.postoffice.server;

import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.core.i18n.DisplayMessageResolver;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.util.IdGenerator;
import com.cheeseocean.im.postoffice.config.PostOfficeProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.cheeseocean.im.postoffice.handler.MessageHandlerRegistry;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import org.springframework.stereotype.Component;

/**
 * TCP 网关入站处理器，负责建连注册与已解码 {@link ClientEnvelope} 的收发。
 *
 * @author xxxcrel
 */
@Component
@ChannelHandler.Sharable
public class TcpServerHandler extends AbstractGatewayChannelHandler<ClientEnvelope> {

    public TcpServerHandler(
            ConnectionManager connectionManager,
            MessageHandlerRegistry messageHandlerRegistry,
            BusinessMessageExecutor businessMessageExecutor,
            PostOfficeProperties serverProperties) {
        super(connectionManager, messageHandlerRegistry, businessMessageExecutor,
                () -> serverProperties.getTcp().getAuthTimeoutSeconds());
    }

    @Override
    protected String protocolName() {
        return "TCP";
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        log.debug("event=tcp_channel_active remote={}", ctx.channel().remoteAddress());
        try {
            String connectionId = IdGenerator.generateUUID();
            String clientIp = getClientIp(ctx);

            UserConnection connection = new UserConnection();
            connection.setConnectionId(connectionId);
            connection.setChannel(ctx.channel());
            connection.setClientIp(clientIp);
            connection.setProtocol("TCP");

            if (!connectionManager.registerPendingConnection(connection)) {
                log.warn("event=tcp_pending_register_failed connectionId={} remote={}",
                        connectionId, ctx.channel().remoteAddress());
                ctx.close();
                return;
            }

            log.debug("event=tcp_connection_created connectionId={} clientIp={}", connectionId, clientIp);
            scheduleAuthTimeoutCheck(ctx, connection);
            sendMessage(ctx, ServerEnvelope.connect(
                    "system",
                    DisplayMessageResolver.defaultResolver().resolve(
                            DisplayMessageResolver.KEY_GATEWAY_CONNECTED, "Connected")));
        } catch (Exception e) {
            log.error("event=tcp_channel_active_failed", SafeLogSanitizer.sanitizeThrowable(e));
            ctx.close();
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        log.error("event=tcp_channel_exception remote={}",
                ctx.channel().remoteAddress(), SafeLogSanitizer.sanitizeThrowable(cause));
        ctx.close();
    }

    @Override
    protected ClientEnvelope decodeEnvelope(ClientEnvelope msg) {
        return msg;
    }

    @Override
    protected void writeEnvelope(ChannelHandlerContext ctx, ServerEnvelope envelope) {
        ctx.writeAndFlush(envelope);
    }
}
