package com.cheeseocean.im.postoffice.push;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageResp;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchResult;
import com.cheeseocean.im.common.api.dto.dispatch.GatewayPushFrame;
import com.cheeseocean.im.common.api.dto.user.KickoffCommand;
import com.cheeseocean.im.common.api.enums.DispatchResultCode;
import com.cheeseocean.im.common.api.enums.GatewayPushFrameType;
import com.cheeseocean.im.common.api.enums.GatewayPushStatus;
import com.cheeseocean.im.common.api.rpc.OnlineDispatcher;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import org.slf4j.Logger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

/**
 * 直连推流服务端帧处理器。
 *
 * <p>心跳帧在 EventLoop 直接回写，投递与踢线命令派发到独立工作池，不阻塞网关 I/O 线程。
 * 仅当本地分发返回确定性结果时才返回 {@code DELIVERED / NO_CONN / UNWRITABLE}；
 * {@code WRITE_PENDING / DELIVERY_IN_PROGRESS} 返回 {@code FAILED}，促使调用方回退节点队列强聚合。</p>
 */
@ChannelHandler.Sharable
public class GatewayPushServerHandler extends SimpleChannelInboundHandler<ByteBuf> {

    private static final Logger log = CommonLoggers.POSTOFFICE;

    private final OnlineDispatcher onlineDispatcher;
    private final ConnectionManager connectionManager;
    private final ObjectMapper objectMapper;
    private final ExecutorService controlExecutor;
    private final ExecutorService[] deliveryShards;
    private final byte[] expectedTokenBytes;

    public GatewayPushServerHandler(OnlineDispatcher onlineDispatcher,
                                   ConnectionManager connectionManager,
                                   ObjectMapper objectMapper,
                                   ExecutorService controlExecutor,
                                   ExecutorService[] deliveryShards,
                                   String authToken) {
        this.onlineDispatcher = onlineDispatcher;
        this.connectionManager = connectionManager;
        this.objectMapper = objectMapper;
        this.controlExecutor = controlExecutor;
        this.deliveryShards = deliveryShards;
        this.expectedTokenBytes = authToken == null || authToken.isBlank()
                ? null
                : authToken.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) {
        GatewayPushFrame frame;
        try {
            byte[] bytes = new byte[msg.readableBytes()];
            msg.readBytes(bytes);
            frame = objectMapper.readValue(bytes, GatewayPushFrame.class);
        } catch (Exception exception) {
            log.warn("直连推流帧反序列化失败", exception);
            return;
        }

        long requestId = frame.getRequestId();
        GatewayPushFrameType type;
        try {
            type = GatewayPushFrameType.fromCode(frame.getFrameType());
        } catch (IllegalArgumentException exception) {
            writeFrame(ctx, GatewayPushFrame.response(requestId, GatewayPushStatus.REJECTED, "unknown frame type"));
            return;
        }

        if (!isAuthorized(frame.getAuthToken())) {
            writeFrame(ctx, GatewayPushFrame.response(requestId, GatewayPushStatus.REJECTED, "unauthorized"));
            return;
        }

        switch (type) {
            case PING -> writeFrame(ctx, GatewayPushFrame.pong(requestId));
            case KICKOFF_REQ -> submit(ctx, controlExecutor, requestId, () -> handleKickoff(ctx, frame));
            case DELIVERY_REQ -> {
                ExecutorService shard = selectDeliveryShard(frame.getDeliveryReq());
                submit(ctx, shard, requestId, () -> handleDelivery(ctx, frame));
            }
            default -> writeFrame(ctx, GatewayPushFrame.response(requestId, GatewayPushStatus.REJECTED, "unsupported frame"));
        }
    }

    private void submit(ChannelHandlerContext ctx, ExecutorService executor, long requestId, Runnable task) {
        try {
            executor.execute(task);
        } catch (RejectedExecutionException exception) {
            writeFrame(ctx, GatewayPushFrame.response(requestId, GatewayPushStatus.REJECTED, "executor overloaded"));
        }
    }

    private void handleDelivery(ChannelHandlerContext ctx, GatewayPushFrame frame) {
        long requestId = frame.getRequestId();
        DispatchMessageReq req = frame.getDeliveryReq();
        if (req == null) {
            writeFrame(ctx, GatewayPushFrame.response(requestId, GatewayPushStatus.REJECTED, "deliveryReq missing"));
            return;
        }
        try {
            DispatchMessageResp resp = onlineDispatcher.dispatchMessage(req);
            GatewayPushStatus status = classifyDispatchResp(resp);
            writeFrame(ctx, GatewayPushFrame.response(requestId, status, status.getDesc()));
        } catch (Exception exception) {
            log.warn("直连推流本地分发异常，userId={}", req.getUserId(), exception);
            writeFrame(ctx, GatewayPushFrame.response(requestId, GatewayPushStatus.FAILED, exception.getMessage()));
        }
    }

    private void handleKickoff(ChannelHandlerContext ctx, GatewayPushFrame frame) {
        long requestId = frame.getRequestId();
        KickoffCommand command = frame.getKickoffCommand();
        if (command == null) {
            writeFrame(ctx, GatewayPushFrame.response(requestId, GatewayPushStatus.REJECTED, "kickoffCommand missing"));
            return;
        }
        try {
            executeKickoff(command);
            writeFrame(ctx, GatewayPushFrame.response(requestId, GatewayPushStatus.DELIVERED, "OK"));
        } catch (Exception exception) {
            log.warn("直连推流踢线执行异常，userId={}", command.getUserId(), exception);
            writeFrame(ctx, GatewayPushFrame.response(requestId, GatewayPushStatus.FAILED, exception.getMessage()));
        }
    }

    private void executeKickoff(KickoffCommand command) {
        if (hasText(command.getConnectionId())) {
            connectionManager.kickConnectionById(
                    command.getConnectionId(),
                    command.getLoginLeaseGeneration(),
                    command.getReason());
        } else if (hasText(command.getDeviceId()) && hasText(command.getUserId())) {
            connectionManager.kickDeviceConnections(command.getUserId(), command.getDeviceId(), command.getReason());
        } else if (hasText(command.getSessionId())) {
            connectionManager.kickSessionConnections(command.getSessionId(), command.getReason());
        } else if (hasText(command.getUserId())) {
            connectionManager.kickUserConnections(command.getUserId(), command.getReason());
        }
    }

    static GatewayPushStatus classifyDispatchResp(DispatchMessageResp resp) {
        if (resp == null || resp.getResults() == null || resp.getResults().isEmpty()) {
            return GatewayPushStatus.NO_CONN;
        }
        List<DispatchResult> results = resp.getResults();
        boolean anyNonTerminal = false;
        boolean anySendFailed = false;
        boolean allNotFound = true;
        for (DispatchResult result : results) {
            if (result == null) {
                anyNonTerminal = true;
                allNotFound = false;
                continue;
            }
            if (result.isSuccess()) {
                return GatewayPushStatus.DELIVERED;
            }
            String code = result.getCode();
            if (DispatchResultCode.CONNECTION_NOT_FOUND.getCode().equals(code)) {
                continue;
            }
            allNotFound = false;
            if (DispatchResultCode.SEND_FAILED.getCode().equals(code)) {
                anySendFailed = true;
            } else {
                // WRITE_PENDING / DELIVERY_IN_PROGRESS / DEDUP_UNAVAILABLE / DEDUP_COMMIT_FAILED 均回退队列
                anyNonTerminal = true;
            }
        }
        if (allNotFound) {
            return GatewayPushStatus.NO_CONN;
        }
        if (anyNonTerminal) {
            return GatewayPushStatus.FAILED;
        }
        return anySendFailed ? GatewayPushStatus.UNWRITABLE : GatewayPushStatus.FAILED;
    }

    private ExecutorService selectDeliveryShard(DispatchMessageReq req) {
        if (deliveryShards.length == 1 || req == null || req.getUserId() == null) {
            return deliveryShards[0];
        }
        int idx = Math.floorMod(req.getUserId().hashCode(), deliveryShards.length);
        return deliveryShards[idx];
    }

    private boolean isAuthorized(String token) {
        if (expectedTokenBytes == null) {
            return true;
        }
        if (token == null) {
            return false;
        }
        return MessageDigest.isEqual(expectedTokenBytes, token.getBytes(StandardCharsets.UTF_8));
    }

    private void writeFrame(ChannelHandlerContext ctx, GatewayPushFrame response) {
        if (!ctx.channel().isActive()) {
            return;
        }
        try {
            byte[] encoded = objectMapper.writeValueAsBytes(response);
            ctx.writeAndFlush(Unpooled.wrappedBuffer(encoded));
        } catch (Exception exception) {
            log.warn("直连推流响应序列化失败，requestId={}", response.getRequestId(), exception);
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.warn("直连推流连接异常，remote={}", ctx.channel().remoteAddress(), cause);
        ctx.close();
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
