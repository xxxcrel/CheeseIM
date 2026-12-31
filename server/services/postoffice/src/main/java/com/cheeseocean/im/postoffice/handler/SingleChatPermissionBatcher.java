package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionRequest;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionResult;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionService;
import com.cheeseocean.im.common.core.cache.BoundedLocalCache;
import com.cheeseocean.im.common.core.concurrent.DaemonThreadFactory;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.postoffice.config.PostOfficeProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongConsumer;
import java.util.function.Supplier;

/**
 * 网关单聊发送权限非阻塞单飞 + 有界异步微批聚合器。
 *
 * <p>热路径优先命中 {@link BoundedLocalCache} 短 TTL L1 缓存直接返回（零等待、零 RPC、零阻塞）；
 * L1 未命中时对相同 {@code (senderId, receiverId, conversationId)} 通过 {@link ConcurrentHashMap}
 * 与 {@link CompletableFuture#copy()} 执行非阻塞 single-flight 合并（严禁 {@code .join()} 阻塞），
 * 再由单一有界队列与守护聚合线程按 {@code batchSize} / {@code lingerMs} 双阈值合批调用
 * {@link MessageSendPermissionService#checkBatch(List)}。</p>
 *
 * <p>仅缓存非拦截允许结果，被拉黑、{@code BLOCK}、{@code null} 与异常始终 fail-closed 并不写入 L1；
 * 通过队列容量、排队等待超时与 {@link Semaphore} 并发许可严格封顶在途内存与下游 RPC 压力。</p>
 *
 * @author xxxcrel
 */
public final class SingleChatPermissionBatcher {

    static final String EVENT_QUEUE_FULL = "permission_batch_queue_full";
    static final String EVENT_QUEUE_TIMEOUT = "permission_batch_queue_timeout";

    private static final Logger log = CommonLoggers.POSTOFFICE;
    private static final long WARN_LOG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1L);
    private static final long SHUTDOWN_JOIN_TIMEOUT_MS = 2_000L;

    private final Supplier<MessageSendPermissionService> delegateSupplier;
    private final PostOfficeProperties.SendPermissionCacheConfig cacheConfig;
    private final BoundedLocalCache<String, MessageSendPermissionResult> cache;
    private final ConcurrentHashMap<String, CompletableFuture<MessageSendPermissionResult>> inFlight =
            new ConcurrentHashMap<>();

    private final boolean batchEnabled;
    private final int batchSize;
    private final long lingerMs;
    private final int queueCapacity;
    private final int maxInflightBatches;
    private final long maxWaitMs;
    private final long maxWaitNanos;

    private final ArrayBlockingQueue<PendingEntry> queue;
    private final Semaphore inflightPermits;
    private final AtomicInteger inflightBatches = new AtomicInteger(0);
    private final ExecutorService rpcExecutor;
    private final Thread aggregatorThread;
    private final AtomicBoolean running = new AtomicBoolean(true);

    private final RateLimitedWarn queueFullWarn = new RateLimitedWarn();
    private final RateLimitedWarn queueTimeoutWarn = new RateLimitedWarn();
    private final RateLimitedWarn rpcFailureWarn = new RateLimitedWarn();

    public SingleChatPermissionBatcher(
            Supplier<MessageSendPermissionService> delegateSupplier,
            PostOfficeProperties.SendPermissionCacheConfig cacheConfig,
            boolean batchEnabled,
            int batchSize,
            long lingerMs,
            int queueCapacity,
            int maxInflightBatches,
            long maxWaitMs) {
        this.delegateSupplier = Objects.requireNonNull(delegateSupplier, "delegateSupplier must not be null");
        this.cacheConfig = cacheConfig;
        int maxEntries = cacheConfig != null && cacheConfig.getMaxEntries() > 0
                ? cacheConfig.getMaxEntries()
                : 100_000;
        this.cache = new BoundedLocalCache<>(maxEntries);
        this.batchEnabled = batchEnabled;
        this.batchSize = Math.max(1, batchSize);
        this.lingerMs = Math.max(0L, lingerMs);
        this.queueCapacity = Math.max(1, queueCapacity);
        this.maxInflightBatches = Math.max(1, maxInflightBatches);
        this.maxWaitMs = Math.max(0L, maxWaitMs);
        this.maxWaitNanos = TimeUnit.MILLISECONDS.toNanos(this.maxWaitMs);

        if (this.batchEnabled) {
            this.queue = new ArrayBlockingQueue<>(this.queueCapacity);
            this.inflightPermits = new Semaphore(this.maxInflightBatches);
            this.rpcExecutor = new ThreadPoolExecutor(
                    this.maxInflightBatches,
                    this.maxInflightBatches,
                    0L,
                    TimeUnit.MILLISECONDS,
                    new LinkedBlockingQueue<>(),
                    new DaemonThreadFactory("postoffice-perm-rpc-"));
            this.aggregatorThread = new Thread(this::runAggregator, "postoffice-perm-batch-agg");
            this.aggregatorThread.setDaemon(true);
            this.aggregatorThread.start();
        } else {
            this.queue = null;
            this.inflightPermits = null;
            this.rpcExecutor = null;
            this.aggregatorThread = null;
        }

        ImMetrics.registerPermissionBatcherGauges(
                this::queuedCount,
                this::queueCapacity,
                this::inflightBatchCount);
    }

    /**
     * 非阻塞查询单聊发送权限：L1 命中立即返回；未命中时经单飞去重并进入有界微批队列或直连回退路径。
     */
    public CompletableFuture<MessageSendPermissionResult> checkAsync(MessageSendPermissionRequest request) {
        MessageSendPermissionService delegate = delegateSupplier.get();
        if (delegate == null) {
            return CompletableFuture.completedFuture(null);
        }
        if (request == null) {
            return CompletableFuture.completedFuture(null);
        }
        boolean canKey = request.getSenderId() != null && request.getReceiverId() != null;
        boolean cacheEnabled = canKey && !isCacheDisabled(cacheConfig);
        String key = cacheEnabled ? cacheKey(request) : null;

        if (cacheEnabled) {
            MessageSendPermissionResult cached = cache.getIfPresent(key, System.currentTimeMillis());
            if (cached != null) {
                return CompletableFuture.completedFuture(cached);
            }
        }

        if (!batchEnabled) {
            return checkDirect(delegate, request, key, cacheEnabled);
        }

        if (!running.get()) {
            return CompletableFuture.failedFuture(
                    new PermissionBatchOverloadException("Single-chat permission batcher shutting down"));
        }

        if (key != null) {
            return enqueueWithSingleFlight(request, key);
        }
        return enqueueDirect(request);
    }

    /** 返回当前聚合队列内待合并条目数。 */
    public int queuedCount() {
        return queue == null ? 0 : queue.size();
    }

    /** 返回当前聚合队列容量上限。 */
    public int queueCapacity() {
        return batchEnabled ? queueCapacity : 0;
    }

    /** 返回当前在途批量 RPC 数。 */
    public int inflightBatchCount() {
        return inflightBatches.get();
    }

    /** 返回当前单飞表内活跃 key 数（测试与内部诊断用）。 */
    int inFlightKeyCount() {
        return inFlight.size();
    }

    /**
     * 停机排空：立即终止聚合线程，并以 {@link ErrorCode#SERVICE_UNAVAILABLE} 完成全部剩余排队及单飞 Future，
     * 确保零 Future 泄漏。
     */
    @PreDestroy
    public void shutdown() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        if (aggregatorThread != null) {
            aggregatorThread.interrupt();
            try {
                aggregatorThread.join(SHUTDOWN_JOIN_TIMEOUT_MS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        drainAndFailRemaining();
        failRemainingInFlight();
        if (rpcExecutor != null) {
            rpcExecutor.shutdown();
        }
    }

    private CompletableFuture<MessageSendPermissionResult> checkDirect(
            MessageSendPermissionService delegate,
            MessageSendPermissionRequest request,
            String key,
            boolean cacheEnabled) {
        if (!cacheEnabled || key == null) {
            try {
                return CompletableFuture.completedFuture(delegate.check(request));
            } catch (Throwable throwable) {
                return CompletableFuture.failedFuture(throwable);
            }
        }
        CompletableFuture<MessageSendPermissionResult> created = new CompletableFuture<>();
        CompletableFuture<MessageSendPermissionResult> existing = inFlight.putIfAbsent(key, created);
        if (existing != null) {
            return existing.copy();
        }
        try {
            MessageSendPermissionResult fresh = delegate.check(request);
            long activeTtlMs = activeTtlMillis(cacheConfig);
            if (activeTtlMs > 0L && isCacheableAllowedResult(fresh)) {
                cache.put(key, fresh, jitteredTtl(activeTtlMs), System.currentTimeMillis());
            } else {
                cache.invalidate(key);
            }
            inFlight.remove(key, created);
            created.complete(fresh);
            return created.copy();
        } catch (Throwable throwable) {
            cache.invalidate(key);
            inFlight.remove(key, created);
            created.completeExceptionally(throwable);
            return created.copy();
        } finally {
            inFlight.remove(key, created);
        }
    }

    private CompletableFuture<MessageSendPermissionResult> enqueueWithSingleFlight(
            MessageSendPermissionRequest request,
            String key) {
        CompletableFuture<MessageSendPermissionResult> created = new CompletableFuture<>();
        CompletableFuture<MessageSendPermissionResult> existing = inFlight.putIfAbsent(key, created);
        if (existing != null) {
            return existing.copy();
        }
        created.whenComplete((ignoredResult, ignoredThrowable) -> inFlight.remove(key, created));

        if (!running.get()) {
            failKeyedFuture(
                    key,
                    created,
                    new PermissionBatchOverloadException("Single-chat permission batcher shutting down"));
            return created.copy();
        }

        PendingEntry entry = new PendingEntry(request, key, System.nanoTime(), created);
        if (!queue.offer(entry)) {
            ImMetrics.gatewayEvent(EVENT_QUEUE_FULL);
            queueFullWarn.warn(suppressed -> log.warn(
                    "event=permission_batch_queue_full capacity={} inflightBatches={} suppressed={}",
                    queueCapacity, inflightBatches.get(), suppressed));
            failEntry(entry, new PermissionBatchOverloadException("Single-chat permission batch queue full"));
            return created.copy();
        }
        if (!running.get() && queue.remove(entry)) {
            failEntry(entry, new PermissionBatchOverloadException("Single-chat permission batcher shutting down"));
        }
        return created.copy();
    }

    private CompletableFuture<MessageSendPermissionResult> enqueueDirect(MessageSendPermissionRequest request) {
        CompletableFuture<MessageSendPermissionResult> future = new CompletableFuture<>();
        PendingEntry entry = new PendingEntry(request, null, System.nanoTime(), future);
        if (!queue.offer(entry)) {
            ImMetrics.gatewayEvent(EVENT_QUEUE_FULL);
            queueFullWarn.warn(suppressed -> log.warn(
                    "event=permission_batch_queue_full capacity={} inflightBatches={} suppressed={}",
                    queueCapacity, inflightBatches.get(), suppressed));
            future.completeExceptionally(
                    new PermissionBatchOverloadException("Single-chat permission batch queue full"));
            return future;
        }
        if (!running.get() && queue.remove(entry)) {
            future.completeExceptionally(
                    new PermissionBatchOverloadException("Single-chat permission batcher shutting down"));
        }
        return future;
    }

    private void runAggregator() {
        List<PendingEntry> rawBatch = new ArrayList<>(Math.min(batchSize, 64));
        try {
            while (running.get()) {
                rawBatch.clear();
                PendingEntry first;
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

                List<PendingEntry> liveBatch = filterExpired(rawBatch);
                if (liveBatch.isEmpty()) {
                    continue;
                }
                if (!running.get()) {
                    failBatch(liveBatch, new PermissionBatchOverloadException(
                            "Single-chat permission batcher shutting down"));
                    break;
                }

                try {
                    inflightPermits.acquire();
                } catch (InterruptedException interrupted) {
                    failBatch(liveBatch, new PermissionBatchOverloadException(
                            "Single-chat permission batcher shutting down"));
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
                    failBatch(liveBatch, new PermissionBatchOverloadException(
                            "Single-chat permission batcher shutting down"));
                    break;
                }

                dispatchBatch(List.copyOf(liveBatch));
            }
        } finally {
            drainAndFailRemaining();
        }
    }

    private void collectWithinLingerWindow(List<PendingEntry> rawBatch) {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(lingerMs);
        while (rawBatch.size() < batchSize && running.get()) {
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                break;
            }
            try {
                PendingEntry next = queue.poll(remainingNanos, TimeUnit.NANOSECONDS);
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

    private List<PendingEntry> filterExpired(List<PendingEntry> entries) {
        if (maxWaitNanos <= 0L) {
            return entries;
        }
        long nowNanos = System.nanoTime();
        List<PendingEntry> live = null;
        int expiredCount = 0;
        for (int i = 0; i < entries.size(); i++) {
            PendingEntry entry = entries.get(i);
            if (nowNanos - entry.enqueuedAtNanos() > maxWaitNanos) {
                expiredCount++;
                ImMetrics.gatewayEvent(EVENT_QUEUE_TIMEOUT);
                failEntry(entry, new PermissionBatchOverloadException(
                        "Single-chat permission batch queue wait timeout"));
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
                    "event=permission_batch_queue_timeout dropped={} maxWaitMs={} queued={} inflightBatches={} suppressed={}",
                    dropped, maxWaitMs, queue.size(), inflightBatches.get(), suppressed));
            return live;
        }
        return entries;
    }

    private void dispatchBatch(List<PendingEntry> batch) {
        inflightBatches.incrementAndGet();
        try {
            rpcExecutor.execute(() -> executeBatch(batch));
        } catch (Throwable rejected) {
            inflightBatches.decrementAndGet();
            inflightPermits.release();
            failBatch(batch, new PermissionBatchOverloadException(
                    "Single-chat permission batch executor rejected"));
        }
    }

    private void executeBatch(List<PendingEntry> batch) {
        long startedAtNanos = ImMetrics.startTimer();
        List<MessageSendPermissionResult> responses = null;
        Throwable failure = null;
        try {
            MessageSendPermissionService delegate = delegateSupplier.get();
            if (delegate == null) {
                responses = new ArrayList<>(batch.size());
                for (int i = 0; i < batch.size(); i++) {
                    responses.add(null);
                }
            } else {
                List<MessageSendPermissionRequest> requests = new ArrayList<>(batch.size());
                for (PendingEntry entry : batch) {
                    requests.add(entry.request());
                }
                List<MessageSendPermissionResult> result = delegate.checkBatch(requests);
                if (result == null || result.size() != batch.size()) {
                    int actualSize = result == null ? -1 : result.size();
                    rpcFailureWarn.warn(suppressed -> log.warn(
                            "event=permission_batch_rpc_size_mismatch expected={} actual={} suppressed={}",
                            batch.size(), actualSize, suppressed));
                    failure = new PermissionBatchOverloadException(
                            "Single-chat permission batch response size mismatch");
                } else {
                    responses = result;
                }
            }
        } catch (Throwable throwable) {
            Throwable root = GatewayErrorMapper.unwrap(throwable);
            rpcFailureWarn.warn(suppressed -> log.warn(
                    "event=permission_batch_rpc_failed batchSize={} suppressed={} exception={}",
                    batch.size(), suppressed, SafeLogSanitizer.exceptionSummary(root)));
            failure = new PermissionBatchOverloadException("Single-chat permission batch RPC unavailable");
        } finally {
            ImMetrics.permissionBatch(batch.size(), startedAtNanos);
            inflightBatches.decrementAndGet();
            inflightPermits.release();
        }

        if (failure != null) {
            for (PendingEntry entry : batch) {
                if (entry.cacheKey() != null) {
                    cache.invalidate(entry.cacheKey());
                }
                failEntry(entry, failure);
            }
            return;
        }

        long activeTtlMs = activeTtlMillis(cacheConfig);
        long nowMillis = System.currentTimeMillis();
        for (int i = 0; i < batch.size(); i++) {
            PendingEntry entry = batch.get(i);
            MessageSendPermissionResult result = responses.get(i);
            String key = entry.cacheKey();
            if (key != null) {
                if (running.get() && activeTtlMs > 0L && isCacheableAllowedResult(result)) {
                    cache.put(key, result, jitteredTtl(activeTtlMs), nowMillis);
                } else {
                    cache.invalidate(key);
                }
                inFlight.remove(key, entry.future());
            }
            entry.future().complete(result);
        }
    }

    private void drainAndFailRemaining() {
        if (queue == null) {
            return;
        }
        List<PendingEntry> remaining = new ArrayList<>();
        queue.drainTo(remaining);
        if (!remaining.isEmpty()) {
            failBatch(remaining, new PermissionBatchOverloadException(
                    "Single-chat permission batcher shutting down"));
        }
    }

    private void failRemainingInFlight() {
        PermissionBatchOverloadException shutdownError =
                new PermissionBatchOverloadException("Single-chat permission batcher shutting down");
        for (Map.Entry<String, CompletableFuture<MessageSendPermissionResult>> entry : inFlight.entrySet()) {
            if (inFlight.remove(entry.getKey(), entry.getValue())) {
                entry.getValue().completeExceptionally(shutdownError);
            }
        }
    }

    private void failBatch(List<PendingEntry> batch, Throwable failure) {
        for (PendingEntry entry : batch) {
            failEntry(entry, failure);
        }
    }

    private void failEntry(PendingEntry entry, Throwable failure) {
        failKeyedFuture(entry.cacheKey(), entry.future(), failure);
    }

    private void failKeyedFuture(
            String key,
            CompletableFuture<MessageSendPermissionResult> future,
            Throwable failure) {
        if (key != null) {
            inFlight.remove(key, future);
        }
        future.completeExceptionally(failure);
    }

    private static String cacheKey(MessageSendPermissionRequest request) {
        return request.getSenderId() + "|" + request.getReceiverId() + "|"
                + (request.getConversationId() == null ? "" : request.getConversationId());
    }

    private static boolean isCacheDisabled(PostOfficeProperties.SendPermissionCacheConfig config) {
        return config == null || !config.isEnabled() || config.getTtlMs() <= 0L || config.getMaxEntries() <= 0;
    }

    private static long activeTtlMillis(PostOfficeProperties.SendPermissionCacheConfig config) {
        return isCacheDisabled(config) ? 0L : config.getTtlMs();
    }

    private static boolean isCacheableAllowedResult(MessageSendPermissionResult result) {
        if (result == null || result.isBlockedByReceiver()) {
            return false;
        }
        try {
            ReceiveOption globalOpt = ReceiveOption.fromCode(result.getGlobalReceiveOption());
            ReceiveOption convOpt = ReceiveOption.fromCode(result.getConversationReceiveOption());
            return globalOpt != ReceiveOption.BLOCK && convOpt != ReceiveOption.BLOCK;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static long jitteredTtl(long baseTtlMs) {
        if (baseTtlMs <= 5L) {
            return baseTtlMs;
        }
        long jitterBound = Math.max(1L, baseTtlMs / 5L);
        return baseTtlMs + ThreadLocalRandom.current().nextLong(jitterBound + 1L);
    }

    private record PendingEntry(
            MessageSendPermissionRequest request,
            String cacheKey,
            long enqueuedAtNanos,
            CompletableFuture<MessageSendPermissionResult> future) {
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
    static final class PermissionBatchOverloadException extends BusinessException {

        private static final long serialVersionUID = 1L;

        PermissionBatchOverloadException(String message) {
            super(ErrorCode.SERVICE_UNAVAILABLE, message);
        }

        @Override
        public Throwable fillInStackTrace() {
            return this;
        }
    }
}
