package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.core.concurrent.DaemonThreadFactory;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.LongConsumer;

/**
 * 网关状态回执（{@code CHAT_DELIVERY} / {@code CHAT_READ}）有界异步微批聚合器。
 *
 * <p>单类型维护单一有界聚合队列与一条守护聚合线程，在 {@code batchSize} 与 {@code lingerMs}
 * 双阈值下将突发回执合并为单次批量 RPC，并由 {@link Semaphore} 与固定大小 RPC 池严格限制
 * 在途批次数。每个请求按位置 1:1 映射回独立 {@link CompletableFuture}，不做跨设备折叠，
 * 且通过队列容量、排队等待超时与并发许可将内存占用硬性封顶在
 * {@code queueCapacity + maxInflightBatches * batchSize} 量级。</p>
 *
 * @param <Req>  单条批请求命令类型
 * @param <Resp> 单条批响应结果类型
 * @author xxxcrel
 */
public final class StatusReceiptBatcher<Req, Resp> {

    static final String EVENT_QUEUE_FULL = "status_batch_queue_full";
    static final String EVENT_QUEUE_TIMEOUT = "status_batch_queue_timeout";

    private static final Logger log = CommonLoggers.POSTOFFICE;
    private static final long WARN_LOG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1L);
    private static final long SHUTDOWN_JOIN_TIMEOUT_MS = 2_000L;

    private final String kind;
    private final int batchSize;
    private final long lingerMs;
    private final int queueCapacity;
    private final int maxInflightBatches;
    private final long maxWaitMs;
    private final long maxWaitNanos;
    private final Function<List<Req>, List<Resp>> batchInvoker;

    private final ArrayBlockingQueue<PendingEntry<Req, Resp>> queue;
    private final Semaphore inflightPermits;
    private final AtomicInteger inflightBatches = new AtomicInteger(0);
    private final ExecutorService rpcExecutor;
    private final Thread aggregatorThread;
    private final AtomicBoolean running = new AtomicBoolean(true);

    private final RateLimitedWarn queueFullWarn = new RateLimitedWarn();
    private final RateLimitedWarn queueTimeoutWarn = new RateLimitedWarn();
    private final RateLimitedWarn rpcFailureWarn = new RateLimitedWarn();

    public StatusReceiptBatcher(
            String kind,
            int batchSize,
            long lingerMs,
            int queueCapacity,
            int maxInflightBatches,
            long maxWaitMs,
            Function<List<Req>, List<Resp>> batchInvoker) {
        this.kind = (kind == null || kind.isBlank()) ? "unknown" : kind;
        this.batchSize = Math.max(1, batchSize);
        this.lingerMs = Math.max(0L, lingerMs);
        this.queueCapacity = Math.max(1, queueCapacity);
        this.maxInflightBatches = Math.max(1, maxInflightBatches);
        this.maxWaitMs = Math.max(0L, maxWaitMs);
        this.maxWaitNanos = TimeUnit.MILLISECONDS.toNanos(this.maxWaitMs);
        this.batchInvoker = Objects.requireNonNull(batchInvoker, "batchInvoker must not be null");

        this.queue = new ArrayBlockingQueue<>(this.queueCapacity);
        this.inflightPermits = new Semaphore(this.maxInflightBatches);
        this.rpcExecutor = new ThreadPoolExecutor(
                this.maxInflightBatches,
                this.maxInflightBatches,
                0L,
                TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(),
                new DaemonThreadFactory("postoffice-status-rpc-" + this.kind + "-"));
        this.aggregatorThread = new Thread(this::runAggregator, "postoffice-status-batch-agg-" + this.kind);
        this.aggregatorThread.setDaemon(true);
        this.aggregatorThread.start();

        ImMetrics.registerStatusBatcherGauges(
                this.kind,
                this::queuedCount,
                this::queueCapacity,
                this::inflightBatchCount);
    }

    /**
     * 非阻塞提交单条状态回执请求；队列满载或停机时立即返回 {@link ErrorCode#SERVICE_UNAVAILABLE} 失败 Future。
     */
    public CompletableFuture<Resp> submit(Req request) {
        if (request == null) {
            return CompletableFuture.completedFuture(null);
        }
        if (!running.get()) {
            return CompletableFuture.failedFuture(
                    new StatusBatchOverloadException("Status receipt batcher shutting down"));
        }
        PendingEntry<Req, Resp> entry = new PendingEntry<>(request, System.nanoTime(), new CompletableFuture<>());
        if (!queue.offer(entry)) {
            ImMetrics.gatewayEvent(EVENT_QUEUE_FULL);
            queueFullWarn.warn(suppressed -> log.warn(
                    "event=status_batch_queue_full kind={} capacity={} inflightBatches={} suppressed={}",
                    kind, queueCapacity, inflightBatches.get(), suppressed));
            return CompletableFuture.failedFuture(
                    new StatusBatchOverloadException("Status receipt batch queue full"));
        }
        if (!running.get() && queue.remove(entry)) {
            entry.future().completeExceptionally(
                    new StatusBatchOverloadException("Status receipt batcher shutting down"));
        }
        return entry.future();
    }

    /** 返回当前聚合队列内待合并条目数。 */
    public int queuedCount() {
        return queue.size();
    }

    /** 返回当前聚合队列容量上限。 */
    public int queueCapacity() {
        return queueCapacity;
    }

    /** 返回当前在途批量 RPC 数。 */
    public int inflightBatchCount() {
        return inflightBatches.get();
    }

    /**
     * 停止聚合器并立即将尚未派发的排队 Future 以 {@link ErrorCode#SERVICE_UNAVAILABLE} 完成，避免停机挂起或泄漏。
     */
    public void shutdown() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        aggregatorThread.interrupt();
        try {
            aggregatorThread.join(SHUTDOWN_JOIN_TIMEOUT_MS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        drainAndFailRemaining();
        rpcExecutor.shutdown();
    }

    private void runAggregator() {
        List<PendingEntry<Req, Resp>> rawBatch = new ArrayList<>(Math.min(batchSize, 64));
        try {
            while (running.get()) {
                rawBatch.clear();
                PendingEntry<Req, Resp> first;
                try {
                    first = queue.take();
                } catch (InterruptedException interrupted) {
                    if (!running.get()) {
                        break;
                    }
                    continue;
                }
                rawBatch.add(first);
                if (rawBatch.size() < batchSize) {
                    queue.drainTo(rawBatch, batchSize - rawBatch.size());
                }
                if (rawBatch.size() < batchSize && lingerMs > 0L && running.get()) {
                    collectWithinLingerWindow(rawBatch);
                }

                List<PendingEntry<Req, Resp>> liveBatch = filterExpired(rawBatch);
                if (liveBatch.isEmpty()) {
                    continue;
                }
                if (!running.get()) {
                    failBatch(liveBatch, new StatusBatchOverloadException("Status receipt batcher shutting down"));
                    break;
                }

                try {
                    inflightPermits.acquire();
                } catch (InterruptedException interrupted) {
                    failBatch(liveBatch, new StatusBatchOverloadException("Status receipt batcher shutting down"));
                    if (!running.get()) {
                        break;
                    }
                    continue;
                }

                liveBatch = filterExpired(liveBatch);
                if (liveBatch.isEmpty()) {
                    inflightPermits.release();
                    continue;
                }
                if (!running.get()) {
                    inflightPermits.release();
                    failBatch(liveBatch, new StatusBatchOverloadException("Status receipt batcher shutting down"));
                    break;
                }

                dispatchBatch(List.copyOf(liveBatch));
            }
        } finally {
            drainAndFailRemaining();
        }
    }

    private void collectWithinLingerWindow(List<PendingEntry<Req, Resp>> rawBatch) {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(lingerMs);
        while (rawBatch.size() < batchSize && running.get()) {
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                break;
            }
            try {
                PendingEntry<Req, Resp> next = queue.poll(remainingNanos, TimeUnit.NANOSECONDS);
                if (next == null) {
                    break;
                }
                rawBatch.add(next);
                if (rawBatch.size() < batchSize) {
                    queue.drainTo(rawBatch, batchSize - rawBatch.size());
                }
            } catch (InterruptedException interrupted) {
                if (!running.get()) {
                    break;
                }
            }
        }
    }

    private List<PendingEntry<Req, Resp>> filterExpired(List<PendingEntry<Req, Resp>> entries) {
        if (maxWaitNanos <= 0L) {
            return entries;
        }
        long nowNanos = System.nanoTime();
        List<PendingEntry<Req, Resp>> live = null;
        int expiredCount = 0;
        for (int i = 0; i < entries.size(); i++) {
            PendingEntry<Req, Resp> entry = entries.get(i);
            if (nowNanos - entry.enqueuedAtNanos() > maxWaitNanos) {
                expiredCount++;
                ImMetrics.gatewayEvent(EVENT_QUEUE_TIMEOUT);
                entry.future().completeExceptionally(
                        new StatusBatchOverloadException("Status receipt batch queue wait timeout"));
                if (live == null) {
                    live = new ArrayList<>(entries.size() - 1);
                    for (int j = 0; j < i; j++) {
                        live.add(entries.get(j));
                    }
                }
            } else if (live != null) {
                live.add(entry);
            }
        }
        if (expiredCount > 0) {
            int dropped = expiredCount;
            queueTimeoutWarn.warn(suppressed -> log.warn(
                    "event=status_batch_queue_timeout kind={} dropped={} maxWaitMs={} queued={} inflightBatches={} suppressed={}",
                    kind, dropped, maxWaitMs, queue.size(), inflightBatches.get(), suppressed));
            return live;
        }
        return entries;
    }

    private void dispatchBatch(List<PendingEntry<Req, Resp>> batch) {
        inflightBatches.incrementAndGet();
        try {
            rpcExecutor.execute(() -> executeBatch(batch));
        } catch (Throwable rejected) {
            inflightBatches.decrementAndGet();
            inflightPermits.release();
            failBatch(batch, new StatusBatchOverloadException("Status receipt batch executor rejected"));
        }
    }

    private void executeBatch(List<PendingEntry<Req, Resp>> batch) {
        long startedAtNanos = ImMetrics.startTimer();
        List<Resp> responses = null;
        Throwable failure = null;
        try {
            List<Req> requests = new ArrayList<>(batch.size());
            for (PendingEntry<Req, Resp> entry : batch) {
                requests.add(entry.request());
            }
            List<Resp> result = batchInvoker.apply(requests);
            if (result == null || result.size() != batch.size()) {
                int actualSize = result == null ? -1 : result.size();
                rpcFailureWarn.warn(suppressed -> log.warn(
                        "event=status_batch_rpc_size_mismatch kind={} expected={} actual={} suppressed={}",
                        kind, batch.size(), actualSize, suppressed));
                failure = new StatusBatchOverloadException("Status receipt batch response size mismatch");
            } else {
                responses = result;
            }
        } catch (Throwable throwable) {
            Throwable root = GatewayErrorMapper.unwrap(throwable);
            if (root instanceof BusinessException businessException
                    && businessException.getErrorCode() != ErrorCode.SERVICE_UNAVAILABLE) {
                failure = businessException;
            } else {
                rpcFailureWarn.warn(suppressed -> log.warn(
                        "event=status_batch_rpc_failed kind={} batchSize={} suppressed={} exception={}",
                        kind, batch.size(), suppressed, SafeLogSanitizer.exceptionSummary(root)));
                failure = new StatusBatchOverloadException("Status receipt batch RPC unavailable");
            }
        } finally {
            ImMetrics.statusBatch(kind, batch.size(), startedAtNanos);
            inflightBatches.decrementAndGet();
            inflightPermits.release();
        }
        if (failure != null) {
            failBatch(batch, failure);
        } else {
            for (int i = 0; i < batch.size(); i++) {
                batch.get(i).future().complete(responses.get(i));
            }
        }
    }

    private void drainAndFailRemaining() {
        List<PendingEntry<Req, Resp>> remaining = new ArrayList<>();
        queue.drainTo(remaining);
        if (!remaining.isEmpty()) {
            failBatch(remaining, new StatusBatchOverloadException("Status receipt batcher shutting down"));
        }
    }

    private static <Req, Resp> void failBatch(
            List<PendingEntry<Req, Resp>> batch,
            Throwable failure) {
        for (PendingEntry<Req, Resp> entry : batch) {
            entry.future().completeExceptionally(failure);
        }
    }

    private record PendingEntry<Req, Resp>(
            Req request,
            long enqueuedAtNanos,
            CompletableFuture<Resp> future) {
    }

    private static final class RateLimitedWarn {

        private final AtomicLong lastLogNanos = new AtomicLong(System.nanoTime() - WARN_LOG_INTERVAL_NANOS);
        private final AtomicLong suppressed = new AtomicLong(0L);

        private void warn(LongConsumer loggerAction) {
            long now = System.nanoTime();
            long last = lastLogNanos.get();
            if (now - last >= WARN_LOG_INTERVAL_NANOS && lastLogNanos.compareAndSet(last, now)) {
                loggerAction.accept(suppressed.getAndSet(0L));
            } else {
                suppressed.incrementAndGet();
            }
        }
    }

    /**
     * 无堆栈轻量过载异常，统一映射为 {@link ErrorCode#SERVICE_UNAVAILABLE}，避免过载期抓取调用栈。
     */
    static final class StatusBatchOverloadException extends BusinessException {

        private static final long serialVersionUID = 1L;

        StatusBatchOverloadException(String message) {
            super(ErrorCode.SERVICE_UNAVAILABLE, message);
        }

        @Override
        public Throwable fillInStackTrace() {
            return this;
        }
    }
}
