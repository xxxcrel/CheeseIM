package com.cheeseocean.im.postoffice.delivery;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchResult;
import com.cheeseocean.im.common.api.enums.DispatchResultCode;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.dedup.DeliveryDedupStore;
import io.netty.channel.ChannelFuture;
import io.netty.util.concurrent.ScheduledFuture;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.springframework.stereotype.Component;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 超出同步响应期限的 ChannelFuture 终态收口器。
 *
 * <p>Netty listener 只投递一个轻量任务，Redis commit/abort 始终在专用有界线程池执行，
 * 禁止阻塞 EventLoop。</p>
 *
 * @author xxxcrel
 */
@Component
public class DeliveryWriteFinalizer {

    private static final Logger log = CommonLoggers.POSTOFFICE;

    private final ConnectionManager connectionManager;
    private final ThreadPoolExecutor executor;

    public DeliveryWriteFinalizer(
            ConnectionManager connectionManager,
            ServerProperties serverProperties) {
        this.connectionManager = connectionManager;
        ServerProperties.DeliveryConfig config = serverProperties.getDelivery();
        int threads = config.getActualCompletionThreads();
        this.executor = new ThreadPoolExecutor(
                threads,
                threads,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(Math.max(1, config.getCompletionQueueCapacity())),
                new CompletionThreadFactory(),
                new ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * future 完成后异步提交或释放 claim。
     *
     * <p>队列已满时不在 EventLoop 降级执行 Redis；claim 依赖短 TTL 自动恢复。</p>
     */
    public void finalizeWhenComplete(ChannelFuture writeFuture, DeliveryDedupStore.Claim claim) {
        writeFuture.addListener(completed -> {
            try {
                executor.execute(() -> finalizeClaim(writeFuture, claim));
            } catch (RejectedExecutionException exception) {
                log.error("Delivery completion queue full, claim will recover by TTL, key={}", claim.key());
            }
        });
    }

    /**
     * 异步等待单连接写入回执并在专用有界线程池执行 Redis 去重 commit/abort；
     * 若超过 {@code timeoutMs} 仍未写完则返回 {@link DispatchResultCode#WRITE_PENDING}，并保留后台终态收口。
     */
    public CompletableFuture<DispatchResult> awaitAndFinalizeAsync(
            ChannelFuture writeFuture,
            DeliveryDedupStore.Claim claim,
            String connectionId,
            long timeoutMs) {
        CompletableFuture<DispatchResult> resultFuture = new CompletableFuture<>();
        AtomicBoolean timedOut = new AtomicBoolean(false);
        ScheduledFuture<?> timeoutTask = writeFuture.channel().eventLoop().schedule(() -> {
            if (timedOut.compareAndSet(false, true)) {
                resultFuture.complete(new DispatchResult(
                        connectionId,
                        false,
                        DispatchResultCode.WRITE_PENDING.getCode(),
                        DispatchResultCode.WRITE_PENDING.getDesc()));
            }
        }, Math.max(1L, timeoutMs), TimeUnit.MILLISECONDS);

        writeFuture.addListener(completed -> {
            timeoutTask.cancel(false);
            boolean lateSettlement = !timedOut.compareAndSet(false, true);
            // 始终离开 Netty EventLoop 再发起 Redis 借连与去重提交，避免连接池争用或同步回退阻塞公网 I/O 线程。
            Runnable task = () -> {
                if (writeFuture.isSuccess()) {
                    CompletableFuture<Boolean> commitFuture = connectionManager.commitDeliveryAsync(claim);
                    if (commitFuture != null) {
                        commitFuture.whenComplete((committed, throwable) -> {
                            boolean ok = throwable == null && Boolean.TRUE.equals(committed);
                            if (lateSettlement) {
                                if (!ok) {
                                    log.error("Failed to commit delayed delivery claim, key={}", claim.key());
                                }
                                return;
                            }
                            if (ok) {
                                resultFuture.complete(new DispatchResult(
                                        connectionId, true, DispatchResultCode.OK.getCode(), DispatchResultCode.OK.getDesc()));
                            } else {
                                resultFuture.complete(new DispatchResult(
                                        connectionId, false,
                                        DispatchResultCode.DEDUP_COMMIT_FAILED.getCode(),
                                        DispatchResultCode.DEDUP_COMMIT_FAILED.getDesc()));
                            }
                        });
                        return;
                    }
                    if (lateSettlement) {
                        finalizeClaim(writeFuture, claim);
                        return;
                    }
                    if (connectionManager.commitDelivery(claim)) {
                        resultFuture.complete(new DispatchResult(
                                connectionId, true, DispatchResultCode.OK.getCode(), DispatchResultCode.OK.getDesc()));
                    } else {
                        resultFuture.complete(new DispatchResult(
                                connectionId, false,
                                DispatchResultCode.DEDUP_COMMIT_FAILED.getCode(),
                                DispatchResultCode.DEDUP_COMMIT_FAILED.getDesc()));
                    }
                } else {
                    CompletableFuture<Boolean> abortFuture = connectionManager.abortDeliveryAsync(claim);
                    if (abortFuture != null) {
                        abortFuture.whenComplete((aborted, throwable) -> {
                            if (lateSettlement) {
                                if (throwable != null || !Boolean.TRUE.equals(aborted)) {
                                    log.warn("Failed to abort delayed delivery claim, key={}", claim.key());
                                }
                                return;
                            }
                            resultFuture.complete(new DispatchResult(
                                    connectionId, false,
                                    DispatchResultCode.SEND_FAILED.getCode(),
                                    DispatchResultCode.SEND_FAILED.getDesc()));
                        });
                        return;
                    }
                    if (lateSettlement) {
                        finalizeClaim(writeFuture, claim);
                        return;
                    }
                    connectionManager.abortDelivery(claim);
                    resultFuture.complete(new DispatchResult(
                            connectionId, false,
                            DispatchResultCode.SEND_FAILED.getCode(),
                            DispatchResultCode.SEND_FAILED.getDesc()));
                }
            };
            try {
                executor.execute(task);
            } catch (RejectedExecutionException exception) {
                log.error("Delivery completion queue full, claim will recover by TTL, key={}", claim.key());
                if (!lateSettlement) {
                    resultFuture.complete(new DispatchResult(
                            connectionId, false,
                            DispatchResultCode.WRITE_PENDING.getCode(),
                            DispatchResultCode.WRITE_PENDING.getDesc()));
                }
            }
        });
        return resultFuture;
    }

    /**
     * 暴露投递终态收口专用有界执行器，用于把异步去重后的编码、写通道与 commit/abort 切离 Lettuce I/O 线程。
     */
    public Executor completionExecutor() {
        return executor;
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdown();
    }

    private void finalizeClaim(ChannelFuture writeFuture, DeliveryDedupStore.Claim claim) {
        if (writeFuture.isSuccess()) {
            if (!connectionManager.commitDelivery(claim)) {
                log.error("Failed to commit delayed delivery claim, key={}", claim.key());
            }
            return;
        }
        if (!connectionManager.abortDelivery(claim)) {
            log.warn("Failed to abort delayed delivery claim, key={}", claim.key());
        }
    }

    private static final class CompletionThreadFactory implements ThreadFactory {
        private final AtomicInteger sequence = new AtomicInteger();

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable,
                    "postoffice-delivery-finalizer-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }
}
