package com.cheeseocean.im.postoffice.server;

import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.cheeseocean.im.postoffice.handler.AsyncMessageHandler;
import com.cheeseocean.im.postoffice.handler.HeartbeatMessageHandler;
import com.cheeseocean.im.postoffice.handler.MessageHandler;
import com.cheeseocean.im.postoffice.handler.MessageHandlerFactory;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import org.slf4j.Logger;

import java.net.InetSocketAddress;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 网关长连接入站处理器公共基类，统一 TCP 与 WebSocket 的连接生命周期、心跳快路径、
 * 业务线程池分片派发、空闲超时与未认证超时驱逐。
 *
 * @param <T> Netty 入站消息类型（WebSocket 为 {@code BinaryWebSocketFrame}，TCP 为 {@code ClientEnvelope}）
 * @author xxxcrel
 */
public abstract class AbstractGatewayChannelHandler<T> extends SimpleChannelInboundHandler<T> {

    protected static final Logger logger = CommonLoggers.POSTOFFICE;

    protected final ConnectionManager connectionManager;
    protected final MessageHandlerFactory messageHandlerFactory;
    protected final BusinessMessageExecutor businessMessageExecutor;
    protected final int authTimeoutSeconds;

    protected AbstractGatewayChannelHandler(
            ConnectionManager connectionManager,
            MessageHandlerFactory messageHandlerFactory,
            BusinessMessageExecutor businessMessageExecutor,
            int authTimeoutSeconds) {
        this.connectionManager = connectionManager;
        this.messageHandlerFactory = messageHandlerFactory;
        this.businessMessageExecutor = businessMessageExecutor;
        this.authTimeoutSeconds = authTimeoutSeconds;
    }

    /** 协议名称，用于日志与连接元数据标识。 */
    protected abstract String protocolName();

    /** 将协议帧解码为统一 {@link ClientEnvelope}；格式非法时返回 null。 */
    protected abstract ClientEnvelope decodeEnvelope(T msg);

    /** 将统一 {@link ServerEnvelope} 按具体传输协议写出。 */
    protected abstract void writeEnvelope(ChannelHandlerContext ctx, ServerEnvelope envelope);

    /**
     * 协议专有命令拦截钩子（例如 WebSocket 的显式 {@code CONNECT} 响应）；
     * 返回 {@code true} 表示已处理完毕，不再进入 {@link MessageHandlerFactory}。
     */
    protected boolean handleProtocolCommand(
            ChannelHandlerContext ctx,
            UserConnection connection,
            ClientEnvelope envelope) {
        return false;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, T msg) throws Exception {
        String requestId = "system";
        try {
            if (!ctx.channel().isActive() || !ctx.channel().isWritable()) {
                ImMetrics.gatewayEvent("outbound_unwritable");
                ctx.close();
                return;
            }
            ClientEnvelope envelope = decodeEnvelope(msg);
            if (envelope == null) {
                sendErrorResponse(ctx, "system", "消息格式错误");
                return;
            }
            if (envelope.getCommand() == CommandType.CHAT_SEND) {
                envelope.setGatewayRecvAtMs(System.currentTimeMillis());
            }
            if (envelope.getRequestId() != null && !envelope.getRequestId().isBlank()) {
                requestId = envelope.getRequestId();
            }

            UserConnection connection = connectionManager.getConnectionByChannel(ctx.channel());
            if (connection == null) {
                logger.warn("Connection not found for {} channel: {}", protocolName(), ctx.channel().remoteAddress());
                sendErrorResponse(ctx, envelope.getRequestId(), "连接不存在");
                return;
            }

            connection.updateLastActiveTime();
            connection.incrementRecvMsg();

            // 已认证且本地租约有效的心跳直返 EventLoop，避免高频心跳打满业务队列。
            MessageHandler preloadedHandler = null;
            if (envelope.getCommand() == CommandType.HEARTBEAT) {
                preloadedHandler = messageHandlerFactory.getHandler(CommandType.HEARTBEAT);
                if (preloadedHandler instanceof HeartbeatMessageHandler heartbeatHandler) {
                    ServerEnvelope fastResponse = heartbeatHandler.tryHandleFastPath(connection, envelope);
                    if (fastResponse != null) {
                        sendMessage(ctx, fastResponse);
                        return;
                    }
                }
            }

            // Dubbo/Redis 等阻塞业务离开 Netty EventLoop：
            // AUTH 走独立认证池隔离重连风暴；送达/已读/输入态走状态并发池；CHAT_SEND/CHAT_REVOKE 等强序命令走单连接分片池。
            final MessageHandler resolvedHandler = preloadedHandler;
            Runnable task = () -> handleMessage(ctx, connection, envelope, resolvedHandler);
            boolean accepted;
            if (envelope.getCommand() == CommandType.AUTH) {
                accepted = businessMessageExecutor.submitAuth(ctx.channel(), task);
            } else if (isAuxiliaryStatusCommand(envelope.getCommand())) {
                accepted = businessMessageExecutor.submitAuxiliary(ctx.channel(), task);
            } else {
                accepted = businessMessageExecutor.submit(ctx.channel(), task);
            }
            if (!accepted) {
                logger.warn("{} business queue is full: connectionID={}, command={}",
                        protocolName(), connection.getConnectionID(), envelope.getCommand());
                sendErrorResponse(ctx, envelope.getRequestId(), 503, "服务繁忙，请稍后重试");
            }
        } catch (Exception e) {
            logger.error("Failed to process {} message from {}", protocolName(), ctx.channel().remoteAddress(), e);
            sendErrorResponse(ctx, requestId, "消息处理失败");
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        logger.debug("{} channel inactive: {}", protocolName(), ctx.channel().remoteAddress());
        try {
            connectionManager.removeConnectionByChannelAsync(ctx.channel());
        } catch (Exception e) {
            logger.error("Failed to handle {} connection inactive", protocolName(), e);
        } finally {
            super.channelInactive(ctx);
        }
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof IdleStateEvent idleEvent) {
            handleIdleStateEvent(ctx, idleEvent);
        }
        super.userEventTriggered(ctx, evt);
    }

    protected void handleIdleStateEvent(ChannelHandlerContext ctx, IdleStateEvent evt) {
        if (evt.state() == IdleState.ALL_IDLE) {
            logger.warn("{} connection idle timeout: {}", protocolName(), ctx.channel().remoteAddress());
            sendErrorResponse(ctx, "system", "连接超时");
            ctx.close();
        }
    }

    private void handleMessage(
            ChannelHandlerContext ctx,
            UserConnection connection,
            ClientEnvelope envelope,
            MessageHandler preloadedHandler) {
        CommandType commandType = envelope.getCommand();
        try {
            if (handleProtocolCommand(ctx, connection, envelope)) {
                return;
            }
            MessageHandler handler = preloadedHandler != null
                    ? preloadedHandler
                    : messageHandlerFactory.getHandler(commandType);
            if (handler == null) {
                logger.warn("Unsupported command type: {} from {}", commandType, ctx.channel().remoteAddress());
                sendErrorResponse(ctx, envelope.getRequestId(), "不支持的消息类型: " + commandType);
                return;
            }

            if (handler instanceof AsyncMessageHandler asyncHandler) {
                CompletableFuture<MessageHandler.HandleResult> resultFuture =
                        asyncHandler.handleAsync(connection, envelope);
                if (resultFuture == null) {
                    return;
                }
                if (resultFuture.isDone()) {
                    try {
                        applyHandleOutcome(ctx, commandType, envelope.getRequestId(), resultFuture.join(), null);
                    } catch (Throwable throwable) {
                        applyHandleOutcome(ctx, commandType, envelope.getRequestId(), null, throwable);
                    }
                } else {
                    resultFuture.whenComplete((result, throwable) -> {
                        Runnable finish = () -> applyHandleOutcome(
                                ctx, commandType, envelope.getRequestId(), result, throwable);
                        if (ctx.executor() != null && !ctx.executor().inEventLoop()) {
                            ctx.executor().execute(finish);
                        } else {
                            finish.run();
                        }
                    });
                }
            } else {
                MessageHandler.HandleResult result = handler.handle(connection, envelope);
                applyHandleOutcome(ctx, commandType, envelope.getRequestId(), result, null);
            }
        } catch (Exception e) {
            logger.error("Failed to handle {} message: commandType={}, from={}",
                    protocolName(), commandType, ctx.channel().remoteAddress(), e);
            sendErrorResponse(ctx, envelope.getRequestId(), "消息处理异常");
        }
    }

    private void applyHandleOutcome(
            ChannelHandlerContext ctx,
            CommandType commandType,
            String requestId,
            MessageHandler.HandleResult result,
            Throwable throwable) {
        if (throwable != null) {
            logger.error("Failed to handle {} message: commandType={}, from={}",
                    protocolName(), commandType, ctx.channel().remoteAddress(), throwable);
            sendErrorResponse(ctx, requestId, "消息处理异常");
            return;
        }
        if (result == null) {
            return;
        }
        if (result.getResponseEnvelope() != null) {
            sendMessage(ctx, result.getResponseEnvelope());
        }
        if (!result.isSuccess()) {
            logger.warn("Message handling failed: commandType={}, error={}, from={}",
                    commandType, result.getErrorMessage(), ctx.channel().remoteAddress());
        }
        if (result.isShouldClose()) {
            logger.info("Closing {} connection due to handling result: {}",
                    protocolName(), ctx.channel().remoteAddress());
            ctx.close();
        }
    }

    protected void sendMessage(ChannelHandlerContext ctx, ServerEnvelope envelope) {
        try {
            if (!ctx.channel().isActive() || !ctx.channel().isWritable()) {
                ImMetrics.gatewayEvent("outbound_unwritable");
                ctx.close();
                return;
            }
            writeEnvelope(ctx, envelope);
            logger.debug("Sent {} message to {}: command={}, requestId={}",
                    protocolName(), ctx.channel().remoteAddress(), envelope.getCommand(), envelope.getRequestId());
        } catch (Exception e) {
            logger.error("Failed to send {} message to {}", protocolName(), ctx.channel().remoteAddress(), e);
        }
    }

    protected void sendErrorResponse(ChannelHandlerContext ctx, String operationID, String errorMessage) {
        sendErrorResponse(ctx, operationID, 500, errorMessage);
    }

    protected void sendErrorResponse(ChannelHandlerContext ctx, String operationID, int code, String errorMessage) {
        ServerEnvelope envelope = ServerEnvelope.error(
                operationID == null || operationID.isBlank() ? "system" : operationID,
                code,
                errorMessage);
        sendMessage(ctx, envelope);
    }

    protected void scheduleAuthTimeoutCheck(ChannelHandlerContext ctx, UserConnection connection) {
        if (authTimeoutSeconds <= 0 || ctx.executor() == null) {
            return;
        }
        ctx.executor().schedule(() -> {
            if (ctx.channel().isActive() && !connection.isAuthenticated()) {
                ImMetrics.gatewayEvent("auth_timeout");
                logger.debug("Closing unauthenticated {} connection after auth timeout: connectionID={}",
                        protocolName(), connection.getConnectionID());
                ctx.close();
            }
        }, authTimeoutSeconds, TimeUnit.SECONDS);
    }

    private static boolean isAuxiliaryStatusCommand(CommandType commandType) {
        return commandType == CommandType.CHAT_DELIVERY
                || commandType == CommandType.CHAT_READ
                || commandType == CommandType.CHAT_TYPING;
    }

    protected String getClientIP(ChannelHandlerContext ctx) {
        try {
            InetSocketAddress socketAddress = (InetSocketAddress) ctx.channel().remoteAddress();
            return socketAddress.getAddress().getHostAddress();
        } catch (Exception e) {
            logger.warn("Failed to get client IP", e);
            return "unknown";
        }
    }
}
