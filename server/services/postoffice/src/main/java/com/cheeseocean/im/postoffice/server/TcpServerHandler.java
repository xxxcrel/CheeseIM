package com.cheeseocean.im.postoffice.server;

import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.core.util.IdGenerator;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.cheeseocean.im.postoffice.handler.MessageHandlerFactory;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * TCP 网关入站处理器，负责建连注册与已解码 {@link ClientEnvelope} 的收发。
 *
 * @author xxxcrel
 */
@Component
@ChannelHandler.Sharable
public class TcpServerHandler extends AbstractGatewayChannelHandler<ClientEnvelope> {

    @Autowired
    public TcpServerHandler(
            ConnectionManager connectionManager,
            MessageHandlerFactory messageHandlerFactory,
            BusinessMessageExecutor businessMessageExecutor,
            ServerProperties serverProperties) {
        super(connectionManager, messageHandlerFactory, businessMessageExecutor,
                serverProperties.getTcp().getAuthTimeoutSeconds());
    }

    public TcpServerHandler(
            ConnectionManager connectionManager,
            MessageHandlerFactory messageHandlerFactory,
            BusinessMessageExecutor businessMessageExecutor) {
        this(connectionManager, messageHandlerFactory, businessMessageExecutor, new ServerProperties());
    }

    @Override
    protected String protocolName() {
        return "TCP";
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        logger.debug("TCP connection established: {}", ctx.channel().remoteAddress());
        try {
            String connectionID = IdGenerator.generateUUID();
            String clientIP = getClientIP(ctx);

            UserConnection connection = new UserConnection();
            connection.setConnectionID(connectionID);
            connection.setChannel(ctx.channel());
            connection.setClientIP(clientIP);
            connection.setProtocol("TCP");

            if (!connectionManager.registerPendingConnection(connection)) {
                logger.warn("Failed to register pending TCP connection: connectionID={}, remoteAddress={}",
                        connectionID, ctx.channel().remoteAddress());
                ctx.close();
                return;
            }

            logger.debug("TCP connection created: connectionID={}, clientIP={}", connectionID, clientIP);
            scheduleAuthTimeoutCheck(ctx, connection);
            sendMessage(ctx, ServerEnvelope.connect("system", "连接成功"));
        } catch (Exception e) {
            logger.error("Failed to handle TCP connection active", e);
            ctx.close();
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        logger.error("Exception in TCP connection: {}", ctx.channel().remoteAddress(), cause);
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
