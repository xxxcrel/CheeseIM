package com.cheeseocean.im.postoffice.server;

import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.cheeseocean.im.postoffice.handler.AsyncMessageHandler;
import com.cheeseocean.im.postoffice.handler.GatewayErrorMapper;
import com.cheeseocean.im.postoffice.handler.HeartbeatMessageHandler;
import com.cheeseocean.im.postoffice.handler.MessageHandler;
import com.cheeseocean.im.postoffice.handler.MessageHandlerRegistry;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import org.slf4j.Logger;

import java.net.InetSocketAddress;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;

/**
 * 网关长连接入站处理器公共基类，统一 TCP 与 WebSocket 的连接生命周期、心跳快路径、
 * 业务线程池分片派发、空闲超时与未认证超时驱逐。
 *
 * @param <T> Netty 入站消息类型（WebSocket 为 {@code BinaryWebSocketFrame}，TCP 为 {@code ClientEnvelope}）
 * @author xxxcrel
 */
public abstract class AbstractGatewayChannelHandler<T> extends SimpleChannelInboundHandler<T> {

    protected static final Logger log = CommonLoggers.POSTOFFICE;

    protected final ConnectionManager connectionManager;
    protected final MessageHandlerRegistry messageHandlerRegistry;
    protected final BusinessMessageExecutor businessMessageExecutor;
    protected final IntSupplier authTimeoutSecondsSupplier;

    protected AbstractGatewayChannelHandler(
            ConnectionManager connectionManager,
            MessageHandlerRegistry messageHandlerRegistry,
            BusinessMessageExecutor businessMessageExecutor,
            IntSupplier authTimeoutSecondsSupplier) {
        this.connectionManager = connectionManager;
        this.messageHandlerRegistry = messageHandlerRegistry;
        this.businessMessageExecutor = businessMessageExecutor;
        this.authTimeoutSecondsSupplier = authTimeoutSecondsSupplier;
    }

    /** 协议名称，用于日志与连接元数据标识。 */
    protected abstract String protocolName();

    /** 将协议帧解码为统一 {@link ClientEnvelope}；格式非法时返回 null。 */
    protected abstract ClientEnvelope decodeEnvelope(T msg);

    /** 将统一 {@link ServerEnvelope} 按具体传输协议写出。 */
    protected abstract void writeEnvelope(ChannelHandlerContext ctx, ServerEnvelope envelope);

    /**
     * 协议专有命令拦截钩子（例如 WebSocket 的显式 {@code CONNECT} 响应）；
     * 返回 {@code true} 表示已处理完毕，不再进入 {@link MessageHandlerRegistry}。
     */
    protected boolean handleProtocolCommand(
            ChannelHandlerContext ctx,
            UserConnection connection,
            ClientEnvelope envelope) {
        return false;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, T msg) throws Exception {
        String requestId = null;
        try {
            if (!ctx.channel().isActive() || !ctx.channel().isWritable()) {
                ImMetrics.gatewayEvent("outbound_unwritable");
                ctx.close();
                return;
            }
            ClientEnvelope envelope = decodeEnvelope(msg);
            if (envelope == null) {
                sendErrorResponse(ctx, null, ErrorCode.INVALID_PARAM);
                return;
            }
            if (envelope.getCommand() == CommandType.CHAT_SEND) {
                envelope.setGatewayRecvAtMs(System.currentTimeMillis());
            }
            requestId = GatewayErrorMapper.normalizeRequestId(envelope.getRequestId());

            UserConnection connection = connectionManager.getConnectionByChannel(ctx.channel());
            if (connection == null) {
                log.warn("event=connection_not_found protocol={} remote={}",
                        protocolName(), ctx.channel().remoteAddress());
                sendErrorResponse(ctx, requestId, ErrorCode.CONNECTION_NOT_AUTHENTICATED);
                return;
            }

            connection.updateLastActiveTime();
            connection.incrementRecvMsg();

            // 已认证且本地租约有效的心跳直返 EventLoop，避免高频心跳打满业务队列。
            MessageHandler preloadedHandler = null;
            if (envelope.getCommand() == CommandType.HEARTBEAT) {
                preloadedHandler = messageHandlerRegistry.getHandler(CommandType.HEARTBEAT);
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
            String queueFullEvent;
            if (envelope.getCommand() == CommandType.AUTH) {
                accepted = businessMessageExecutor.submitAuth(ctx.channel(), task);
                queueFullEvent = "auth_queue_full";
            } else if (isAuxiliaryStatusCommand(envelope.getCommand())) {
                accepted = businessMessageExecutor.submitAuxiliary(ctx.channel(), task);
                queueFullEvent = "status_queue_full";
            } else {
                accepted = businessMessageExecutor.submit(ctx.channel(), task);
                queueFullEvent = "business_queue_full";
            }
            if (!accepted) {
                log.warn("event={} protocol={} connectionId={} command={}",
                        queueFullEvent, protocolName(), connection.getConnectionId(), envelope.getCommand());
                sendErrorResponse(ctx, requestId, ErrorCode.SERVICE_UNAVAILABLE);
            }
        } catch (Exception e) {
            log.error("event=channel_read_failed protocol={} requestId={} remote={}",
                    protocolName(), requestId, ctx.channel().remoteAddress(),
                    SafeLogSanitizer.sanitizeThrowable(e));
            sendErrorResponse(ctx, requestId, GatewayErrorMapper.mapException(e));
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        log.debug("event=channel_inactive protocol={} remote={}", protocolName(), ctx.channel().remoteAddress());
        try {
            connectionManager.removeConnectionByChannelAsync(ctx.channel());
        } catch (Exception e) {
            log.error("event=channel_inactive_handle_failed protocol={}",
                    protocolName(), SafeLogSanitizer.sanitizeThrowable(e));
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
            log.warn("event=connection_idle_timeout protocol={} remote={}",
                    protocolName(), ctx.channel().remoteAddress());
            sendErrorResponse(ctx, null, ErrorCode.SERVICE_UNAVAILABLE);
            ctx.close();
        }
    }

    private void handleMessage(
            ChannelHandlerContext ctx,
            UserConnection connection,
            ClientEnvelope envelope,
            MessageHandler preloadedHandler) {
        CommandType commandType = envelope.getCommand();
        String requestId = GatewayErrorMapper.normalizeRequestId(envelope.getRequestId());
        try {
            if (handleProtocolCommand(ctx, connection, envelope)) {
                return;
            }
            MessageHandler handler = preloadedHandler != null
                    ? preloadedHandler
                    : messageHandlerRegistry.getHandler(commandType);
            if (handler == null) {
                log.warn("event=unsupported_command command={} remote={}",
                        commandType, ctx.channel().remoteAddress());
                sendErrorResponse(ctx, requestId, ErrorCode.INVALID_PARAM);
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
                        applyHandleOutcome(ctx, commandType, requestId, resultFuture.join(), null);
                    } catch (Throwable throwable) {
                        applyHandleOutcome(ctx, commandType, requestId, null, throwable);
                    }
                } else {
                    resultFuture.whenComplete((result, throwable) -> {
                        Runnable finish = () -> applyHandleOutcome(
                                ctx, commandType, requestId, result, throwable);
                        if (ctx.executor() != null && !ctx.executor().inEventLoop()) {
                            ctx.executor().execute(finish);
                        } else {
                            finish.run();
                        }
                    });
                }
            } else {
                MessageHandler.HandleResult result = handler.handle(connection, envelope);
                applyHandleOutcome(ctx, commandType, requestId, result, null);
            }
        } catch (Exception e) {
            log.error("event=message_handle_failed protocol={} command={} requestId={} remote={}",
                    protocolName(), commandType, requestId, ctx.channel().remoteAddress(),
                    SafeLogSanitizer.sanitizeThrowable(e));
            sendErrorResponse(ctx, requestId, GatewayErrorMapper.mapException(e));
        }
    }

    private void applyHandleOutcome(
            ChannelHandlerContext ctx,
            CommandType commandType,
            String requestId,
            MessageHandler.HandleResult result,
            Throwable throwable) {
        if (throwable != null) {
            log.error("event=message_handle_async_failed protocol={} command={} requestId={} remote={}",
                    protocolName(), commandType, requestId, ctx.channel().remoteAddress(),
                    SafeLogSanitizer.sanitizeThrowable(throwable));
            sendErrorResponse(ctx, requestId, GatewayErrorMapper.mapException(throwable));
            return;
        }
        if (result == null) {
            return;
        }
        if (result.getResponseEnvelope() != null) {
            sendMessage(ctx, result.getResponseEnvelope());
        }
        if (!result.isSuccess()) {
            log.debug("event=message_rejected command={} requestId={} error={} remote={}",
                    commandType, requestId, result.getErrorMessage(), ctx.channel().remoteAddress());
        }
        if (result.isShouldClose()) {
            log.info("event=closing_channel_on_result protocol={} requestId={} remote={}",
                    protocolName(), requestId, ctx.channel().remoteAddress());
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
            log.debug("event=outbound_sent protocol={} remote={} command={} requestId={}",
                    protocolName(), ctx.channel().remoteAddress(), envelope.getCommand(), envelope.getRequestId());
        } catch (Exception e) {
            log.error("event=outbound_send_failed protocol={} requestId={} remote={}",
                    protocolName(), envelope == null ? null : envelope.getRequestId(),
                    ctx.channel().remoteAddress(), SafeLogSanitizer.sanitizeThrowable(e));
        }
    }

    protected void sendErrorResponse(ChannelHandlerContext ctx, String requestId, ErrorCode errorCode) {
        sendMessage(ctx, GatewayErrorMapper.toErrorEnvelope(requestId, errorCode));
    }

    protected void scheduleAuthTimeoutCheck(ChannelHandlerContext ctx, UserConnection connection) {
        int authTimeoutSeconds = authTimeoutSecondsSupplier == null ? 0 : authTimeoutSecondsSupplier.getAsInt();
        if (authTimeoutSeconds <= 0 || ctx.executor() == null) {
            return;
        }
        ctx.executor().schedule(() -> {
            if (ctx.channel().isActive() && !connection.isAuthenticated()) {
                ImMetrics.gatewayEvent("auth_timeout");
                log.debug("event=auth_timeout_closing protocol={} connectionId={}",
                        protocolName(), connection.getConnectionId());
                ctx.close();
            }
        }, authTimeoutSeconds, TimeUnit.SECONDS);
    }

    private static boolean isAuxiliaryStatusCommand(CommandType commandType) {
        return commandType == CommandType.CHAT_DELIVERY
                || commandType == CommandType.CHAT_READ
                || commandType == CommandType.CHAT_TYPING;
    }

    protected String getClientIp(ChannelHandlerContext ctx) {
        try {
            InetSocketAddress socketAddress = (InetSocketAddress) ctx.channel().remoteAddress();
            return socketAddress.getAddress().getHostAddress();
        } catch (Exception e) {
            log.warn("event=client_ip_resolve_failed", SafeLogSanitizer.sanitizeThrowable(e));
            return "unknown";
        }
    }
}
