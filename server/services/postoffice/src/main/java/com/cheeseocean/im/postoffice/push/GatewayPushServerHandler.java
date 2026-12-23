package com.cheeseocean.im.postoffice.push;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageResp;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchResult;
import com.cheeseocean.im.common.api.dto.dispatch.GatewayPushFrame;
import com.cheeseocean.im.common.api.dto.user.KickoffCommand;
import com.cheeseocean.im.common.api.enums.DispatchResultCode;
import com.cheeseocean.im.common.api.enums.GatewayPushFrameType;
import com.cheeseocean.im.common.api.enums.GatewayPushStatus;
import com.cheeseocean.im.common.api.protocol.ProtoGatewayPushFrameMapper;
import com.cheeseocean.im.common.api.dispatch.OnlineDispatcher;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.node.LifecycleStateProvider;
import com.cheeseocean.im.postoffice.api.AsyncOnlineDispatcher;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.kickoff.LocalKickoffExecutor;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.timeout.IdleStateEvent;
import org.slf4j.Logger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

/**
 * 直连推流服务端帧处理器。
 *
 * <p>心跳帧在 EventLoop 直接回写，投递与踢线命令派发到独立工作池，不阻塞网关 I/O 线程。
 * 仅当本地分发返回确定性结果时才返回 {@code DELIVERED / NO_CONN / UNWRITABLE}；
 * {@code WRITE_PENDING / DELIVERY_IN_PROGRESS} 返回 {@code FAILED}，交由调用方触发重试。</p>
 *
 * @author xxxcrel
 */
@ChannelHandler.Sharable
public class GatewayPushServerHandler extends SimpleChannelInboundHandler<ByteBuf> {

    private static final Logger log = CommonLoggers.POSTOFFICE;

    private final OnlineDispatcher onlineDispatcher;
    private final ConnectionManager connectionManager;
    private final ExecutorService controlExecutor;
    private final ExecutorService[] deliveryShards;
    private final byte[] expectedTokenBytes;
    private final LifecycleStateProvider lifecycleStateProvider;

    public GatewayPushServerHandler(
            OnlineDispatcher onlineDispatcher,
            ConnectionManager connectionManager,
            ExecutorService controlExecutor,
            ExecutorService[] deliveryShards,
            String authToken) {
        this(onlineDispatcher, connectionManager, controlExecutor, deliveryShards, authToken, null);
    }

    public GatewayPushServerHandler(
            OnlineDispatcher onlineDispatcher,
            ConnectionManager connectionManager,
            ExecutorService controlExecutor,
            ExecutorService[] deliveryShards,
            String authToken,
            LifecycleStateProvider lifecycleStateProvider) {
        this.onlineDispatcher = onlineDispatcher;
        this.connectionManager = connectionManager;
        this.controlExecutor = controlExecutor;
        this.deliveryShards = deliveryShards;
        this.expectedTokenBytes = authToken == null || authToken.isBlank()
                ? null
                : authToken.getBytes(StandardCharsets.UTF_8);
        this.lifecycleStateProvider = lifecycleStateProvider;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) {
        GatewayPushFrame frame;
        try {
            byte[] bytes = new byte[msg.readableBytes()];
            msg.readBytes(bytes);
            frame = ProtoGatewayPushFrameMapper.parse(bytes);
        } catch (Exception exception) {
            log.warn("event=gateway_push_frame_decode_failed exception={}",
                    SafeLogSanitizer.exceptionSummary(exception));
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
            case DELIVERY_BATCH_REQ -> handleDeliveryBatch(ctx, frame);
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

    private void handleDeliveryBatch(ChannelHandlerContext ctx, GatewayPushFrame frame) {
        long requestId = frame.getRequestId();
        List<DispatchMessageReq> batch = frame.getDeliveryBatch();
        if (batch == null || batch.isEmpty()) {
            writeFrame(ctx, GatewayPushFrame.deliveryBatchResponse(requestId, List.of()));
            return;
        }
        List<CompletableFuture<GatewayPushFrame.BatchItemResult>> itemFutures = new ArrayList<>(batch.size());
        for (DispatchMessageReq req : batch) {
            if (req == null) {
                itemFutures.add(CompletableFuture.completedFuture(
                        new GatewayPushFrame.BatchItemResult(GatewayPushStatus.REJECTED, "deliveryReq missing")));
                continue;
            }
            CompletableFuture<GatewayPushFrame.BatchItemResult> itemFuture = new CompletableFuture<>();
            itemFutures.add(itemFuture);
            ExecutorService shard = selectDeliveryShard(req);
            try {
                shard.execute(() -> dispatchSingleItem(req, itemFuture));
            } catch (RejectedExecutionException exception) {
                itemFuture.complete(
                        new GatewayPushFrame.BatchItemResult(GatewayPushStatus.REJECTED, "executor overloaded"));
            }
        }
        CompletableFuture.allOf(itemFutures.toArray(new CompletableFuture<?>[0]))
                .whenComplete((ignored, throwable) -> {
                    List<GatewayPushFrame.BatchItemResult> results = new ArrayList<>(itemFutures.size());
                    for (CompletableFuture<GatewayPushFrame.BatchItemResult> future : itemFutures) {
                        results.add(future.getNow(
                                new GatewayPushFrame.BatchItemResult(GatewayPushStatus.FAILED, "incomplete")));
                    }
                    writeFrame(ctx, GatewayPushFrame.deliveryBatchResponse(requestId, results));
                });
    }

    private void dispatchSingleItem(
            DispatchMessageReq req,
            CompletableFuture<GatewayPushFrame.BatchItemResult> itemFuture) {
        try {
            if (onlineDispatcher instanceof AsyncOnlineDispatcher asyncDispatcher) {
                asyncDispatcher.dispatchMessageAsync(req).whenComplete((resp, throwable) -> {
                    if (throwable != null) {
                        log.warn("event=gateway_push_batch_async_failed userId={}",
                                req.getUserId(), SafeLogSanitizer.sanitizeThrowable(throwable));
                        itemFuture.complete(new GatewayPushFrame.BatchItemResult(
                                GatewayPushStatus.FAILED, SafeLogSanitizer.exceptionSummary(throwable)));
                        return;
                    }
                    GatewayPushStatus status = classifyForCurrentLifecycle(resp);
                    itemFuture.complete(new GatewayPushFrame.BatchItemResult(status, status.getDesc()));
                });
                return;
            }
            DispatchMessageResp resp = onlineDispatcher.dispatchMessage(req);
            GatewayPushStatus status = classifyForCurrentLifecycle(resp);
            itemFuture.complete(new GatewayPushFrame.BatchItemResult(status, status.getDesc()));
        } catch (Exception exception) {
            log.warn("event=gateway_push_batch_failed userId={}",
                    req.getUserId(), SafeLogSanitizer.sanitizeThrowable(exception));
            itemFuture.complete(new GatewayPushFrame.BatchItemResult(
                    GatewayPushStatus.FAILED, SafeLogSanitizer.exceptionSummary(exception)));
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
            if (onlineDispatcher instanceof AsyncOnlineDispatcher asyncDispatcher) {
                asyncDispatcher.dispatchMessageAsync(req).whenComplete((resp, throwable) -> {
                    if (throwable != null) {
                        log.warn("event=gateway_push_async_failed userId={}",
                                req.getUserId(), SafeLogSanitizer.sanitizeThrowable(throwable));
                        writeFrame(ctx, GatewayPushFrame.response(
                                requestId, GatewayPushStatus.FAILED, SafeLogSanitizer.exceptionSummary(throwable)));
                        return;
                    }
                    GatewayPushStatus status = classifyForCurrentLifecycle(resp);
                    writeFrame(ctx, GatewayPushFrame.response(requestId, status, status.getDesc()));
                });
                return;
            }
            DispatchMessageResp resp = onlineDispatcher.dispatchMessage(req);
            GatewayPushStatus status = classifyForCurrentLifecycle(resp);
            writeFrame(ctx, GatewayPushFrame.response(requestId, status, status.getDesc()));
        } catch (Exception exception) {
            log.warn("event=gateway_push_failed userId={}",
                    req.getUserId(), SafeLogSanitizer.sanitizeThrowable(exception));
            writeFrame(ctx, GatewayPushFrame.response(
                    requestId, GatewayPushStatus.FAILED, SafeLogSanitizer.exceptionSummary(exception)));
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
            LocalKickoffExecutor.execute(connectionManager, command);
            writeFrame(ctx, GatewayPushFrame.response(requestId, GatewayPushStatus.DELIVERED, "OK"));
        } catch (Exception exception) {
            log.warn("event=gateway_push_kickoff_failed userId={}",
                    command.getUserId(), SafeLogSanitizer.sanitizeThrowable(exception));
            writeFrame(ctx, GatewayPushFrame.response(
                    requestId, GatewayPushStatus.FAILED, SafeLogSanitizer.exceptionSummary(exception)));
        }
    }

    private GatewayPushStatus classifyForCurrentLifecycle(DispatchMessageResp resp) {
        GatewayPushStatus status = classifyDispatchResp(resp);
        if (status == GatewayPushStatus.NO_CONN
                && lifecycleStateProvider != null
                && lifecycleStateProvider.isDrainingOrStopping()) {
            // 排空期间目标连接可能已迁往新网关，返回可重试 REJECTED 引导 postman 重查最新路由。
            return GatewayPushStatus.REJECTED;
        }
        return status;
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
                // WRITE_PENDING / DELIVERY_IN_PROGRESS / DEDUP_UNAVAILABLE / DEDUP_COMMIT_FAILED 均视为瞬态失败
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
        if (!ctx.channel().isWritable()) {
            log.warn("event=gateway_push_channel_unwritable requestId={} remote={}",
                    response.getRequestId(), ctx.channel().remoteAddress());
            return;
        }
        try {
            byte[] encoded = ProtoGatewayPushFrameMapper.toBytes(response);
            ByteBuf buffer = ctx.alloc().buffer(encoded.length);
            buffer.writeBytes(encoded);
            ctx.writeAndFlush(buffer);
        } catch (Exception exception) {
            log.warn("event=gateway_push_response_encode_failed requestId={}",
                    response.getRequestId(), SafeLogSanitizer.sanitizeThrowable(exception));
        }
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof IdleStateEvent) {
            log.info("event=gateway_push_idle_closed remote={}", ctx.channel().remoteAddress());
            ctx.close();
            return;
        }
        super.userEventTriggered(ctx, evt);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.warn("event=gateway_push_channel_exception remote={}",
                ctx.channel().remoteAddress(), SafeLogSanitizer.sanitizeThrowable(cause));
        ctx.close();
    }
}
