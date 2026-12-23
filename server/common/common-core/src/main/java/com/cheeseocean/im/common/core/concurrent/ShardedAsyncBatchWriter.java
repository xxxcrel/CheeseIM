package com.cheeseocean.im.common.core.concurrent;

import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import org.slf4j.Logger;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BinaryOperator;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 按 shardKey 分桶的多 worker 有界批量 write-behind 缓冲器。
 *
 * <p>核心契约：
 * <ul>
 *   <li>主队列满时溢流到同分片回退队列，两级队列均满时同步落盘并在失败时向调用方抛错（有界背压）。</li>
 *   <li>同批次内按聚合键（coalesceKey）合并重复写入，仅提交收敛后的最终状态。</li>
 *   <li>批写失败时优先归还回退队列，回退队列满时暂存 worker 本地聚合缓冲（不阻塞消费者线程，避免自死锁），
 *       并按指数退避休眠后再重试，避免下游不可用时空转打满 CPU。</li>
 *   <li>{@link #shutdown()} 优雅排空所有分片队列及 worker 本地缓冲并执行最后一次批写。</li>
 * </ul>
 *
 * @param <K> 批次内去重聚合键类型
 * @param <V> 待持久化载荷类型
 * @author xxxcrel
 */
public final class ShardedAsyncBatchWriter<K, V> {

    private static final long POLL_TIMEOUT_MS = 1_000L;
    private static final long DEFAULT_BATCH_LINGER_MS = 15L;
    // 退避上限 500ms 下 120 次约覆盖 60 秒短暂故障窗口，既容忍主从切换又避免永久毒记录无限循环。
    private static final int MAX_RETRY_ATTEMPTS = 120;
    private static final int MAX_FALLBACK_CAPACITY_PER_WORKER = 20_000;
    private static final int MAX_LOCAL_RETRY_CAPACITY_PER_WORKER = 10_000;
    private static final long RETRY_BACKOFF_BASE_MS = 25L;
    private static final long RETRY_BACKOFF_MAX_MS = 500L;
    private static final long SHUTDOWN_RETRY_PAUSE_MS = 25L;
    // 多实例 writer 顺序停机时每个 writer 上限 5s，避免 5 个 writer 串行超过 K8s/Spring 30s 优雅停机窗口被强杀。
    private static final long SHUTDOWN_JOIN_TIMEOUT_MS = 5_000L;

    public record Stats(long accepted, long overflowFallbacks, long retryScheduled, long exhaustedFailures) {
    }

    private record Envelope<K, V>(K coalesceKey, V value, int attempts, long queuedAtMillis) {
    }

    private final String metricName;
    private final int batchSize;
    private final int maxRetryAttempts;
    private final int maxLocalRetryPerWorker;
    private final long batchLingerMs;
    private final Logger log;
    private final Function<V, K> coalesceKeyExtractor;
    private final BinaryOperator<V> valueMerger;
    private final Consumer<List<V>> batchPersister;
    private final Consumer<V> syncPersister;

    private final List<LinkedBlockingQueue<Envelope<K, V>>> queues;
    private final List<LinkedBlockingQueue<Envelope<K, V>>> fallbackQueues;
    private final List<Map<K, Envelope<K, V>>> localRetryBuffers;
    private final List<Thread> workers;

    private final AtomicLong accepted = new AtomicLong();
    private final AtomicLong overflowFallbacks = new AtomicLong();
    private final AtomicLong retryScheduled = new AtomicLong();
    private final AtomicLong exhaustedFailures = new AtomicLong();
    private final AtomicLong inFlight = new AtomicLong();
    private final AtomicLong inFlightOldestQueuedAtMillis = new AtomicLong();
    private final AtomicLong nextBacklogObservationMillis = new AtomicLong();
    private final AtomicInteger localRetryTotal = new AtomicInteger();
    private volatile boolean running = true;

    public ShardedAsyncBatchWriter(
            String metricName,
            String threadNamePrefix,
            Logger log,
            int workerCount,
            int queueCapacityPerWorker,
            int batchSize,
            boolean startWorkers,
            Function<V, K> coalesceKeyExtractor,
            BinaryOperator<V> valueMerger,
            Consumer<List<V>> batchPersister,
            Consumer<V> syncPersister) {
        this(metricName, threadNamePrefix, log, workerCount, queueCapacityPerWorker, batchSize,
                DEFAULT_BATCH_LINGER_MS, startWorkers, coalesceKeyExtractor, valueMerger,
                batchPersister, syncPersister);
    }

    public ShardedAsyncBatchWriter(
            String metricName,
            String threadNamePrefix,
            Logger log,
            int workerCount,
            int queueCapacityPerWorker,
            int batchSize,
            long batchLingerMs,
            boolean startWorkers,
            Function<V, K> coalesceKeyExtractor,
            BinaryOperator<V> valueMerger,
            Consumer<List<V>> batchPersister,
            Consumer<V> syncPersister) {
        this(metricName, threadNamePrefix, log, workerCount, queueCapacityPerWorker, batchSize,
                batchLingerMs, MAX_RETRY_ATTEMPTS, startWorkers,
                coalesceKeyExtractor, valueMerger, batchPersister, syncPersister);
    }

    ShardedAsyncBatchWriter(
            String metricName,
            String threadNamePrefix,
            Logger log,
            int workerCount,
            int queueCapacityPerWorker,
            int batchSize,
            long batchLingerMs,
            int maxRetryAttempts,
            boolean startWorkers,
            Function<V, K> coalesceKeyExtractor,
            BinaryOperator<V> valueMerger,
            Consumer<List<V>> batchPersister,
            Consumer<V> syncPersister) {
        if (workerCount <= 0) {
            throw new IllegalArgumentException("workerCount must be positive");
        }
        if (queueCapacityPerWorker <= 0) {
            throw new IllegalArgumentException("queueCapacityPerWorker must be positive");
        }
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize must be positive");
        }
        this.metricName = Objects.requireNonNull(metricName, "metricName");
        this.log = Objects.requireNonNull(log, "log");
        this.batchSize = batchSize;
        this.maxRetryAttempts = Math.max(1, maxRetryAttempts);
        int fallbackCapacity = Math.max(1, Math.min(queueCapacityPerWorker, MAX_FALLBACK_CAPACITY_PER_WORKER));
        this.maxLocalRetryPerWorker = Math.max(1, Math.min(queueCapacityPerWorker, MAX_LOCAL_RETRY_CAPACITY_PER_WORKER));
        this.batchLingerMs = Math.max(0L, batchLingerMs);
        this.coalesceKeyExtractor = Objects.requireNonNull(coalesceKeyExtractor, "coalesceKeyExtractor");
        this.valueMerger = Objects.requireNonNull(valueMerger, "valueMerger");
        this.batchPersister = Objects.requireNonNull(batchPersister, "batchPersister");
        this.syncPersister = Objects.requireNonNull(syncPersister, "syncPersister");

        this.queues = new ArrayList<>(workerCount);
        this.fallbackQueues = new ArrayList<>(workerCount);
        this.localRetryBuffers = new ArrayList<>(workerCount);
        this.workers = new ArrayList<>(workerCount);
        for (int i = 0; i < workerCount; i++) {
            LinkedBlockingQueue<Envelope<K, V>> queue = new LinkedBlockingQueue<>(queueCapacityPerWorker);
            LinkedBlockingQueue<Envelope<K, V>> fallbackQueue = new LinkedBlockingQueue<>(fallbackCapacity);
            Map<K, Envelope<K, V>> localRetry = new LinkedHashMap<>();
            queues.add(queue);
            fallbackQueues.add(fallbackQueue);
            localRetryBuffers.add(localRetry);
            Thread worker = new Thread(
                    () -> drainLoop(queue, fallbackQueue, localRetry),
                    threadNamePrefix + i);
            worker.setDaemon(true);
            workers.add(worker);
            if (startWorkers) {
                worker.start();
            }
        }
    }

    /**
     * 按分片键入队；已停机或两级队列均满时同步落盘，失败直接抛错由调用方重试。
     */
    public void enqueue(String shardKey, V value) {
        if (!running) {
            persistSynchronously(value);
            accepted.incrementAndGet();
            ImMetrics.writer(metricName, "shutdown_sync");
            return;
        }
        int bucket = bucketIndex(shardKey);
        Envelope<K, V> envelope = new Envelope<>(
                coalesceKeyExtractor.apply(value), value, 0, System.currentTimeMillis());
        if (queues.get(bucket).offer(envelope)) {
            accepted.incrementAndGet();
            observeBacklog(false);
            return;
        }
        if (fallbackQueues.get(bucket).offer(envelope)) {
            accepted.incrementAndGet();
            overflowFallbacks.incrementAndGet();
            ImMetrics.writer(metricName, "fallback");
            observeBacklog(false);
            return;
        }
        persistSynchronously(value);
        accepted.incrementAndGet();
        ImMetrics.writer(metricName, "sync_backpressure");
    }

    public int bucketIndex(String shardKey) {
        return Math.floorMod(shardKey == null ? 0 : shardKey.hashCode(), queues.size());
    }

    public Stats stats() {
        return new Stats(accepted.get(), overflowFallbacks.get(), retryScheduled.get(), exhaustedFailures.get());
    }

    public int pendingRetryCount() {
        int total = localRetryTotal.get();
        for (LinkedBlockingQueue<Envelope<K, V>> fallbackQueue : fallbackQueues) {
            total += fallbackQueue.size();
        }
        return total;
    }

    /**
     * 返回主队列、回退队列与本地重试缓冲合计待落盘条数。
     */
    public long totalQueuedCount() {
        long depth = localRetryTotal.get();
        for (LinkedBlockingQueue<Envelope<K, V>> queue : queues) {
            depth += queue.size();
        }
        for (LinkedBlockingQueue<Envelope<K, V>> queue : fallbackQueues) {
            depth += queue.size();
        }
        return depth;
    }

    /**
     * 返回当前所有缓冲（含本地重试缓冲）中最老待落盘条目的等待毫秒数；无积压时返回 0。
     */
    public long oldestPendingAgeMillis() {
        long oldest = findOldestQueuedAtMillis();
        if (oldest <= 0L) {
            return 0L;
        }
        return Math.max(0L, System.currentTimeMillis() - oldest);
    }

    /**
     * 供单测直接驱动一批数据的聚合与落盘（失败时写入对应分片回退队列）。
     */
    public void persistDirect(List<V> values, Function<V, String> shardKeyExtractor, boolean allowRetry) {
        if (values == null || values.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        List<Envelope<K, V>> envelopes = new ArrayList<>(values.size());
        for (V value : values) {
            envelopes.add(new Envelope<>(coalesceKeyExtractor.apply(value), value, 0, now));
        }
        persistBatch(envelopes, null, null, allowRetry ? shardKeyExtractor : null);
    }

    public void shutdown() {
        shutdown(Duration.ofMillis(SHUTDOWN_JOIN_TIMEOUT_MS));
    }

    /**
     * 优雅停机排空：等待 worker 在限定时长内收敛退出，跨三层缓冲去重合并后按批次落盘，
     * 批写失败时短退避重试并逐条隔离，防止单条毒记录导致同批健康记录被连坐丢弃。
     */
    public void shutdown(Duration timeout) {
        running = false;
        for (Thread worker : workers) {
            worker.interrupt();
        }
        long joinTimeoutMs = timeout == null || timeout.isNegative() || timeout.isZero()
                ? SHUTDOWN_JOIN_TIMEOUT_MS
                : timeout.toMillis();
        awaitWorkers(joinTimeoutMs);
        drainAndFlushRemainingOnShutdown();
        // 二次补排：吸收 running=false 切换瞬间与入队竞态落入主/回退队列的尾部条目。
        drainAndFlushRemainingOnShutdown();
        observeBacklog(true);
    }

    private void drainAndFlushRemainingOnShutdown() {
        List<Envelope<K, V>> remaining = new ArrayList<>();
        for (int i = 0; i < queues.size(); i++) {
            Map<K, Envelope<K, V>> localRetry = localRetryBuffers.get(i);
            synchronized (localRetry) {
                if (!localRetry.isEmpty()) {
                    remaining.addAll(localRetry.values());
                    localRetryTotal.addAndGet(-localRetry.size());
                    localRetry.clear();
                }
            }
            queues.get(i).drainTo(remaining);
            fallbackQueues.get(i).drainTo(remaining);
        }
        if (remaining.isEmpty()) {
            return;
        }
        List<Envelope<K, V>> compacted = compactEnvelopes(remaining);
        for (int start = 0; start < compacted.size(); start += batchSize) {
            List<Envelope<K, V>> chunk = compacted.subList(start, Math.min(start + batchSize, compacted.size()));
            beginInFlight(chunk);
            try {
                flushShutdownChunk(chunk);
            } finally {
                endInFlight(chunk.size());
            }
        }
    }

    private void flushShutdownChunk(List<Envelope<K, V>> chunk) {
        List<V> values = new ArrayList<>(chunk.size());
        for (Envelope<K, V> envelope : chunk) {
            values.add(envelope.value());
        }
        try {
            batchPersister.accept(values);
            return;
        } catch (RuntimeException firstFailure) {
            log.warn("event=writer_shutdown_batch_retry writer={} chunkSize={}",
                    metricName, chunk.size(), SafeLogSanitizer.sanitizeThrowable(firstFailure));
        }
        try {
            Thread.sleep(SHUTDOWN_RETRY_PAUSE_MS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        try {
            batchPersister.accept(values);
            return;
        } catch (RuntimeException retryFailure) {
            log.warn("event=writer_shutdown_batch_isolating writer={} chunkSize={}",
                    metricName, chunk.size(), SafeLogSanitizer.sanitizeThrowable(retryFailure));
        }
        for (Envelope<K, V> entry : chunk) {
            try {
                syncPersister.accept(entry.value());
                ImMetrics.writer(metricName, "shutdown_isolated_success");
            } catch (RuntimeException itemFailure) {
                exhaustedFailures.incrementAndGet();
                ImMetrics.writer(metricName, "shutdown_drop");
                log.error("event=writer_shutdown_item_failed writer={} key={} attempts={}",
                        metricName, entry.coalesceKey(), entry.attempts(),
                        SafeLogSanitizer.sanitizeThrowable(itemFailure));
            }
        }
    }

    private List<Envelope<K, V>> compactEnvelopes(List<Envelope<K, V>> entries) {
        Map<K, Envelope<K, V>> aggregated = new LinkedHashMap<>();
        for (Envelope<K, V> entry : entries) {
            aggregated.merge(entry.coalesceKey(), entry, (existing, incoming) -> new Envelope<>(
                    existing.coalesceKey(),
                    valueMerger.apply(existing.value(), incoming.value()),
                    Math.min(existing.attempts(), incoming.attempts()),
                    Math.min(existing.queuedAtMillis(), incoming.queuedAtMillis())));
        }
        return new ArrayList<>(aggregated.values());
    }

    private void drainLoop(
            LinkedBlockingQueue<Envelope<K, V>> queue,
            LinkedBlockingQueue<Envelope<K, V>> fallbackQueue,
            Map<K, Envelope<K, V>> localRetry) {
        int consecutiveFailures = 0;
        while (running) {
            try {
                List<Envelope<K, V>> batch = pollNextBatch(queue, fallbackQueue, localRetry);
                if (batch.isEmpty()) {
                    continue;
                }
                beginInFlight(batch);
                boolean succeeded;
                try {
                    succeeded = persistBatch(batch, fallbackQueue, localRetry, null);
                } finally {
                    endInFlight(batch.size());
                    observeBacklog(true);
                }
                if (succeeded) {
                    consecutiveFailures = 0;
                } else {
                    consecutiveFailures++;
                    sleepBackoff(consecutiveFailures);
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception exception) {
                log.error("event=writer_drain_failed writer={}", metricName,
                        SafeLogSanitizer.sanitizeThrowable(exception));
            }
        }
    }

    private List<Envelope<K, V>> pollNextBatch(
            LinkedBlockingQueue<Envelope<K, V>> queue,
            LinkedBlockingQueue<Envelope<K, V>> fallbackQueue,
            Map<K, Envelope<K, V>> localRetry) throws InterruptedException {
        List<Envelope<K, V>> batch = new ArrayList<>(batchSize);
        synchronized (localRetry) {
            if (!localRetry.isEmpty()) {
                var iterator = localRetry.values().iterator();
                while (iterator.hasNext() && batch.size() < batchSize) {
                    batch.add(iterator.next());
                    iterator.remove();
                    localRetryTotal.decrementAndGet();
                }
            }
        }
        if (batch.isEmpty()) {
            Envelope<K, V> first = fallbackQueue.poll();
            if (first == null) {
                first = queue.poll(POLL_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            }
            if (first == null) {
                return batch;
            }
            batch.add(first);
        }
        if (batch.size() < batchSize) {
            fallbackQueue.drainTo(batch, batchSize - batch.size());
        }
        if (batch.size() < batchSize) {
            queue.drainTo(batch, batchSize - batch.size());
        }
        // 微批聚合窗口：避免高并发下 worker 唤醒即单条落盘，把多次单条 upsert 合并为单次批量持久化操作。
        if (batchLingerMs > 0L && batch.size() < batchSize && running) {
            long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(batchLingerMs);
            while (batch.size() < batchSize && running) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    break;
                }
                Envelope<K, V> next = queue.poll(remainingNanos, TimeUnit.NANOSECONDS);
                if (next == null) {
                    break;
                }
                batch.add(next);
                if (batch.size() < batchSize) {
                    queue.drainTo(batch, batchSize - batch.size());
                }
            }
        }
        return batch;
    }

    private boolean persistBatch(
            List<Envelope<K, V>> entries,
            LinkedBlockingQueue<Envelope<K, V>> shardFallbackQueue,
            Map<K, Envelope<K, V>> localRetry,
            Function<V, String> fallbackShardKeyExtractor) {
        List<Envelope<K, V>> compacted = compactEnvelopes(entries);
        if (compacted.isEmpty()) {
            return true;
        }
        List<V> values = new ArrayList<>(compacted.size());
        for (Envelope<K, V> envelope : compacted) {
            values.add(envelope.value());
        }
        try {
            batchPersister.accept(values);
            return true;
        } catch (RuntimeException exception) {
            for (Envelope<K, V> entry : compacted) {
                LinkedBlockingQueue<Envelope<K, V>> targetFallback = shardFallbackQueue;
                if (targetFallback == null && fallbackShardKeyExtractor != null) {
                    targetFallback = fallbackQueues.get(bucketIndex(fallbackShardKeyExtractor.apply(entry.value())));
                }
                requeueOrRecordFailure(entry, targetFallback, localRetry, exception);
            }
            return false;
        }
    }

    private void requeueOrRecordFailure(
            Envelope<K, V> entry,
            LinkedBlockingQueue<Envelope<K, V>> targetFallback,
            Map<K, Envelope<K, V>> localRetry,
            RuntimeException exception) {
        if (targetFallback == null) {
            if (tryIsolateSingleEntry(entry, "shutdown_isolated_success")) {
                return;
            }
            exhaustedFailures.incrementAndGet();
            ImMetrics.writer(metricName, "shutdown_drop");
            log.error("event=writer_shutdown_drain_failed writer={} key={} attempts={}",
                    metricName, entry.coalesceKey(), entry.attempts(),
                    SafeLogSanitizer.sanitizeThrowable(exception));
            return;
        }
        int nextAttempts = entry.attempts() + 1;
        if (nextAttempts > maxRetryAttempts) {
            // 重试耗尽前尝试逐条隔离持久化，避免批内单条毒记录连坐丢弃健康记录。
            if (tryIsolateSingleEntry(entry, "retry_isolated_success")) {
                return;
            }
            exhaustedFailures.incrementAndGet();
            ImMetrics.writer(metricName, "retry_dropped");
            log.error("event=writer_retry_exhausted writer={} key={} attempts={}",
                    metricName, entry.coalesceKey(), entry.attempts(),
                    SafeLogSanitizer.sanitizeThrowable(exception));
            return;
        }
        Envelope<K, V> retryEntry = new Envelope<>(
                entry.coalesceKey(),
                entry.value(),
                nextAttempts,
                entry.queuedAtMillis());
        if (targetFallback.offer(retryEntry)) {
            retryScheduled.incrementAndGet();
            ImMetrics.writer(metricName, "retry");
            log.warn("event=writer_persist_requeued writer={} key={} attempt={}",
                    metricName, entry.coalesceKey(), nextAttempts,
                    SafeLogSanitizer.sanitizeThrowable(exception));
            return;
        }
        // 回退队列已满时有界合并进 worker 本地聚合缓冲，既防消费者阻塞自死锁，也防异常期间无界增长 OOM。
        if (localRetry != null) {
            synchronized (localRetry) {
                boolean existed = localRetry.containsKey(retryEntry.coalesceKey());
                if (existed || localRetry.size() < maxLocalRetryPerWorker) {
                    localRetry.merge(retryEntry.coalesceKey(), retryEntry, (existing, incoming) -> new Envelope<>(
                            existing.coalesceKey(),
                            valueMerger.apply(existing.value(), incoming.value()),
                            Math.min(existing.attempts(), incoming.attempts()),
                            Math.min(existing.queuedAtMillis(), incoming.queuedAtMillis())));
                    if (!existed) {
                        localRetryTotal.incrementAndGet();
                    }
                    ImMetrics.writer(metricName, "retry_exhausted_backpressure");
                    return;
                }
            }
        }
        if (tryIsolateSingleEntry(entry, "retry_isolated_success")) {
            return;
        }
        exhaustedFailures.incrementAndGet();
        ImMetrics.writer(metricName, "retry_dropped");
        log.error("event=writer_backpressure_dropped writer={} key={}",
                metricName, entry.coalesceKey(), SafeLogSanitizer.sanitizeThrowable(exception));
    }

    private boolean tryIsolateSingleEntry(Envelope<K, V> entry, String successMetric) {
        try {
            syncPersister.accept(entry.value());
            ImMetrics.writer(metricName, successMetric);
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private void sleepBackoff(int consecutiveFailures) throws InterruptedException {
        int shift = Math.min(consecutiveFailures - 1, 6);
        long delayMs = Math.min(RETRY_BACKOFF_MAX_MS, RETRY_BACKOFF_BASE_MS << shift);
        Thread.sleep(delayMs);
    }

    private void persistSynchronously(V value) {
        try {
            syncPersister.accept(value);
        } catch (RuntimeException exception) {
            exhaustedFailures.incrementAndGet();
            ImMetrics.writer(metricName, "sync_failed");
            throw new IllegalStateException(metricName + " 有界缓冲已满且同步持久化失败", exception);
        }
    }

    private void awaitWorkers(long joinTimeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(100L, joinTimeoutMs));
        for (Thread worker : workers) {
            long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remainingMillis <= 0L) {
                break;
            }
            try {
                worker.join(remainingMillis);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                ImMetrics.writer(metricName, "shutdown_interrupted");
                return;
            }
        }
        if (workers.stream().anyMatch(Thread::isAlive)) {
            ImMetrics.writer(metricName, "shutdown_timeout");
            log.error("event=writer_shutdown_timeout writer={}", metricName);
        }
    }

    private void beginInFlight(List<Envelope<K, V>> entries) {
        long oldestQueuedAt = entries.stream()
                .mapToLong(Envelope::queuedAtMillis)
                .min()
                .orElse(0L);
        inFlight.addAndGet(entries.size());
        inFlightOldestQueuedAtMillis.updateAndGet(existing ->
                existing <= 0 ? oldestQueuedAt : Math.min(existing, oldestQueuedAt));
        ImMetrics.writerBacklog(metricName, "inflight", inFlight.get(), inFlightOldestQueuedAtMillis.get());
    }

    private void endInFlight(int count) {
        long remaining = inFlight.addAndGet(-count);
        if (remaining <= 0) {
            inFlight.set(0);
            inFlightOldestQueuedAtMillis.set(0);
        }
        ImMetrics.writerBacklog(metricName, "inflight", inFlight.get(), inFlightOldestQueuedAtMillis.get());
    }

    private void observeBacklog(boolean force) {
        long now = System.currentTimeMillis();
        if (!force) {
            long next = nextBacklogObservationMillis.get();
            if (now < next || !nextBacklogObservationMillis.compareAndSet(next, now + 1_000L)) {
                return;
            }
        } else {
            nextBacklogObservationMillis.set(now + 1_000L);
        }
        long depth = totalQueuedCount();
        long oldestQueuedAt = findOldestQueuedAtMillis();
        ImMetrics.writerBacklog(metricName, "queued", depth, oldestQueuedAt);
    }

    private long findOldestQueuedAtMillis() {
        long oldestQueuedAt = Long.MAX_VALUE;
        for (LinkedBlockingQueue<Envelope<K, V>> queue : queues) {
            Envelope<K, V> head = queue.peek();
            if (head != null) {
                oldestQueuedAt = Math.min(oldestQueuedAt, head.queuedAtMillis());
            }
        }
        for (LinkedBlockingQueue<Envelope<K, V>> queue : fallbackQueues) {
            Envelope<K, V> head = queue.peek();
            if (head != null) {
                oldestQueuedAt = Math.min(oldestQueuedAt, head.queuedAtMillis());
            }
        }
        for (Map<K, Envelope<K, V>> localRetry : localRetryBuffers) {
            synchronized (localRetry) {
                for (Envelope<K, V> entry : localRetry.values()) {
                    oldestQueuedAt = Math.min(oldestQueuedAt, entry.queuedAtMillis());
                }
            }
        }
        return oldestQueuedAt == Long.MAX_VALUE ? 0L : oldestQueuedAt;
    }
}
