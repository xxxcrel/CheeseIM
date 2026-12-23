package com.cheeseocean.im.postoffice.api;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageResp;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchPayload;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchResult;
import com.cheeseocean.im.common.api.enums.DispatchResultCode;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.dispatch.OnlineDispatcher;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.dedup.DeliveryDedupStore;
import com.cheeseocean.im.postoffice.delivery.DeliveryWriteFinalizer;
import io.netty.channel.ChannelFuture;
import org.apache.dubbo.config.annotation.DubboService;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 在线消息投递入口实现（支持同步 RPC 降级与直连推流全异步下发）。
 *
 * @author xxxcrel
 */
@DubboService(interfaceClass = OnlineDispatcher.class)
public class OnlineDispatcherImpl implements AsyncOnlineDispatcher {

    private final ConnectionManager connectionManager;
    private final DeliveryWriteFinalizer deliveryWriteFinalizer;
    private final long writeTimeoutMs;

    public OnlineDispatcherImpl(
            ConnectionManager connectionManager,
            DeliveryWriteFinalizer deliveryWriteFinalizer,
            ServerProperties serverProperties) {
        this.connectionManager = connectionManager;
        this.deliveryWriteFinalizer = deliveryWriteFinalizer;
        this.writeTimeoutMs = Math.max(1L, serverProperties.getDelivery().getWriteTimeoutMs());
    }

    @Override
    public DispatchMessageResp dispatchMessage(DispatchMessageReq req) {
        long startedAtNanos = ImMetrics.startTimer();
        DispatchMessageResp resp = new DispatchMessageResp();
        if (req == null || req.getUserId() == null || req.getPayload() == null
                || (req.getPayload().getMsg() == null && req.getPayload().getEnvelope() == null)) {
            return resp;
        }

        List<DispatchResult> results = new ArrayList<>();
        DispatchPayload payload = req.getPayload();
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(writeTimeoutMs);

        // 显式指定 connectionId 时逐个校验归属，防止复用或过期连接 ID 导致跨用户误投递。
        if (req.getConnectionIds() != null && !req.getConnectionIds().isEmpty()) {
            for (String connectionId : req.getConnectionIds()) {
                UserConnection connection = connectionManager.getConnection(connectionId);
                if (connection == null || !req.getUserId().equals(connection.getUserId())) {
                    results.add(result(connectionId, false, DispatchResultCode.CONNECTION_NOT_FOUND));
                    continue;
                }
                results.add(dispatch(connection, req.getUserId(), payload, deadlineNanos));
            }
            resp.setResults(results);
            recordDispatchLatency(payload, results, startedAtNanos);
            return resp;
        }

        List<UserConnection> targets = connectionManager.getUserConnections(req.getUserId());
        for (UserConnection connection : targets) {
            results.add(dispatch(connection, req.getUserId(), payload, deadlineNanos));
        }
        resp.setResults(results);
        recordDispatchLatency(payload, results, startedAtNanos);
        return resp;
    }

    @Override
    public CompletableFuture<DispatchMessageResp> dispatchMessageAsync(DispatchMessageReq req) {
        long startedAtNanos = ImMetrics.startTimer();
        if (req == null || req.getUserId() == null || req.getPayload() == null
                || (req.getPayload().getMsg() == null && req.getPayload().getEnvelope() == null)) {
            return CompletableFuture.completedFuture(new DispatchMessageResp());
        }

        List<CompletableFuture<DispatchResult>> futures = new ArrayList<>();
        DispatchPayload payload = req.getPayload();
        // 显式指定 connectionId 时逐个校验归属，防止复用或过期连接 ID 导致跨用户误投递。
        if (req.getConnectionIds() != null && !req.getConnectionIds().isEmpty()) {
            for (String connectionId : req.getConnectionIds()) {
                UserConnection connection = connectionManager.getConnection(connectionId);
                if (connection == null || !req.getUserId().equals(connection.getUserId())) {
                    futures.add(CompletableFuture.completedFuture(
                            result(connectionId, false, DispatchResultCode.CONNECTION_NOT_FOUND)));
                    continue;
                }
                futures.add(dispatchAsync(connection, req.getUserId(), payload));
            }
        } else {
            for (UserConnection connection : connectionManager.getUserConnections(req.getUserId())) {
                futures.add(dispatchAsync(connection, req.getUserId(), payload));
            }
        }
        if (futures.isEmpty()) {
            DispatchMessageResp resp = new DispatchMessageResp();
            resp.setResults(List.of());
            recordDispatchLatency(payload, List.of(), startedAtNanos);
            return CompletableFuture.completedFuture(resp);
        }
        return CompletableFuture.allOf(futures.toArray(new CompletableFuture<?>[0]))
                .thenApply(ignored -> {
                    List<DispatchResult> results = new ArrayList<>(futures.size());
                    for (CompletableFuture<DispatchResult> future : futures) {
                        results.add(future.join());
                    }
                    DispatchMessageResp resp = new DispatchMessageResp();
                    resp.setResults(results);
                    recordDispatchLatency(payload, results, startedAtNanos);
                    return resp;
                });
    }

    private static void recordDispatchLatency(
            DispatchPayload payload,
            List<DispatchResult> results,
            long startedAtNanos) {
        if (payload == null || payload.getMsg() == null) {
            return;
        }
        String stage = OpsConstants.STAGE_E2E_ONLINE_APPROX;
        boolean anyDelivered = false;
        for (DispatchResult result : results) {
            if (DispatchResultCode.DUPLICATE.getCode().equals(result.getCode())) {
                continue;
            }
            if (!result.isSuccess()) {
                ImMetrics.messageStageSample(stage, "failed");
                continue;
            }
            anyDelivered = true;
            long receivedAt = payload.getMsg().getGatewayRecvAtMs();
            if (receivedAt <= 0L) {
                ImMetrics.messageStageSample(stage, "missing");
                continue;
            }
            long e2eMs = System.currentTimeMillis() - receivedAt;
            if (e2eMs < 0L) {
                ImMetrics.messageStageSample(stage, "clock_skew");
                continue;
            }
            ImMetrics.messageStageSample(stage, "valid");
            ImMetrics.messageStageDeltaMs(stage, e2eMs);
        }
        if (results.isEmpty()) {
            ImMetrics.messageStageSample(stage, "failed");
        }
        if (anyDelivered) {
            ImMetrics.messageStageLatency(OpsConstants.STAGE_GATEWAY_SOCKET_WRITE, System.nanoTime() - startedAtNanos);
        }
    }

    private CompletableFuture<DispatchResult> dispatchAsync(
            UserConnection connection,
            String userId,
            DispatchPayload payload) {
        String connectionId = connection.getConnectionId();
        // 兜底：若未显式携带 deliveryId，则退化为 serverMsgId 作为投递去重键。
        String deliveryId = payload.getDeliveryId();
        if (deliveryId == null && payload.getMsg() != null) {
            deliveryId = payload.getMsg().getServerMsgId();
        }
        // 异步申请 (deliveryId, userId, connectionId) 去重租约；不可用时走同步降级方法。
        CompletableFuture<DeliveryDedupStore.Claim> claimFuture =
                connectionManager.claimDeliveryAsync(deliveryId, userId, connectionId);
        if (claimFuture == null) {
            claimFuture = CompletableFuture.completedFuture(
                    connectionManager.claimDelivery(deliveryId, userId, connectionId));
        }
        final String resolvedDeliveryId = deliveryId;
        // 离开 Lettuce I/O EventLoop 再执行序列化、通道写入与 commit/abort，杜绝连接池争用导致 Lettuce 线程自死锁。
        return claimFuture.thenComposeAsync(claim -> {
            // 去重存储不可用时 fail-closed，避免去重失效期间重复下发。
            if (claim == null || claim.status() == DeliveryDedupStore.ClaimStatus.UNAVAILABLE) {
                return CompletableFuture.completedFuture(
                        result(connectionId, false, DispatchResultCode.DEDUP_UNAVAILABLE));
            }
            // 终态短路：L1 或去重存储已确认送达，幂等返回 DUPLICATE 视为成功。
            if (claim.status() == DeliveryDedupStore.ClaimStatus.DELIVERED) {
                return CompletableFuture.completedFuture(result(connectionId, true, DispatchResultCode.DUPLICATE));
            }
            // 并发同投保护：已有在途写入持有租约时直接拒绝，避免同连接乱序双发。
            if (claim.status() == DeliveryDedupStore.ClaimStatus.IN_PROGRESS) {
                return CompletableFuture.completedFuture(
                        result(connectionId, false, DispatchResultCode.DELIVERY_IN_PROGRESS));
            }
            if (claim.status() != DeliveryDedupStore.ClaimStatus.ACQUIRED) {
                return CompletableFuture.completedFuture(
                        result(connectionId, false, DispatchResultCode.DEDUP_UNAVAILABLE));
            }
            ServerEnvelope envelope = payload.getEnvelope() != null
                    ? payload.getEnvelope()
                    : ServerEnvelope.chatRecv(resolvedDeliveryId, payload);
            ChannelFuture writeFuture = connectionManager.writeMessageToConnection(connection, envelope);
            if (writeFuture == null) {
                // 写入未提交到通道时立即 abort 释放去重租约，允许后续重试认领。
                abortAsyncSafe(claim);
                return CompletableFuture.completedFuture(result(connectionId, false, DispatchResultCode.SEND_FAILED));
            }
            if (writeFuture.isDone()) {
                if (writeFuture.isSuccess()) {
                    // 仅当去重终态 commit 成功才返回 OK，commit 失败明确暴露 DEDUP_COMMIT_FAILED。
                    return commitAsyncSafe(claim).thenApply(committed -> Boolean.TRUE.equals(committed)
                            ? result(connectionId, true, DispatchResultCode.OK)
                            : result(connectionId, false, DispatchResultCode.DEDUP_COMMIT_FAILED));
                }
                abortAsyncSafe(claim);
                return CompletableFuture.completedFuture(result(connectionId, false, DispatchResultCode.SEND_FAILED));
            }
            // 写入尚未完成时交由 Finalizer 异步等待并在写完成/超时后完成 commit 或 abort。
            return deliveryWriteFinalizer.awaitAndFinalizeAsync(writeFuture, claim, connectionId, writeTimeoutMs);
        }, deliveryWriteFinalizer.completionExecutor());
    }

    private CompletableFuture<Boolean> commitAsyncSafe(DeliveryDedupStore.Claim claim) {
        CompletableFuture<Boolean> future = connectionManager.commitDeliveryAsync(claim);
        return future != null ? future : CompletableFuture.completedFuture(connectionManager.commitDelivery(claim));
    }

    private void abortAsyncSafe(DeliveryDedupStore.Claim claim) {
        CompletableFuture<Boolean> future = connectionManager.abortDeliveryAsync(claim);
        if (future == null) {
            connectionManager.abortDelivery(claim);
        }
    }

    private DispatchResult dispatch(
            UserConnection connection,
            String userId,
            DispatchPayload payload,
            long deadlineNanos) {
        String connectionId = connection.getConnectionId();
        String deliveryId = payload.getDeliveryId();
        if (deliveryId == null && payload.getMsg() != null) {
            deliveryId = payload.getMsg().getServerMsgId();
        }
        DeliveryDedupStore.Claim claim = connectionManager.claimDelivery(deliveryId, userId, connectionId);
        // L1/去重终态短路：已投递过则幂等返回 DUPLICATE，在途冲突则返回 DELIVERY_IN_PROGRESS。
        if (claim.status() == DeliveryDedupStore.ClaimStatus.DELIVERED) {
            return result(connectionId, true, DispatchResultCode.DUPLICATE);
        }
        if (claim.status() == DeliveryDedupStore.ClaimStatus.IN_PROGRESS) {
            return result(connectionId, false, DispatchResultCode.DELIVERY_IN_PROGRESS);
        }
        if (claim.status() != DeliveryDedupStore.ClaimStatus.ACQUIRED) {
            return result(connectionId, false, DispatchResultCode.DEDUP_UNAVAILABLE);
        }
        ServerEnvelope envelope = payload.getEnvelope() != null
                ? payload.getEnvelope()
                : ServerEnvelope.chatRecv(deliveryId, payload);
        ChannelFuture writeFuture = connectionManager.writeMessageToConnection(connection, envelope);
        if (writeFuture == null) {
            connectionManager.abortDelivery(claim);
            return result(connectionId, false, DispatchResultCode.SEND_FAILED);
        }
        long remainingNanos = deadlineNanos - System.nanoTime();
        // 若当前处于通道所属 EventLoop 线程、剩余超时不足或同步等待超时，禁止阻塞 EventLoop，
        // 转挂异步监听在写完成时完成 commit/abort 并向上游返回 WRITE_PENDING。
        if (connection.getChannel().eventLoop().inEventLoop()
                || (remainingNanos <= 0L && !writeFuture.isDone())
                || (!writeFuture.isDone()
                && !writeFuture.awaitUninterruptibly(remainingNanos, TimeUnit.NANOSECONDS))) {
            deliveryWriteFinalizer.finalizeWhenComplete(writeFuture, claim);
            return result(connectionId, false, DispatchResultCode.WRITE_PENDING);
        }
        if (writeFuture.isSuccess()) {
            if (connectionManager.commitDelivery(claim)) {
                return result(connectionId, true, DispatchResultCode.OK);
            }
            return result(connectionId, false, DispatchResultCode.DEDUP_COMMIT_FAILED);
        }
        // 写入失败时立即释放去重租约，避免阻塞后续投递重试。
        connectionManager.abortDelivery(claim);
        return result(connectionId, false, DispatchResultCode.SEND_FAILED);
    }

    private DispatchResult result(String connectionId, boolean success, DispatchResultCode code) {
        return new DispatchResult(connectionId, success, code.getCode(), code.getDesc());
    }
}
