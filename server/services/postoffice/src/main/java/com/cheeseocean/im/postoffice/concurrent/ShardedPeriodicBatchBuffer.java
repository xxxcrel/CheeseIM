package com.cheeseocean.im.postoffice.concurrent;

import com.cheeseocean.im.common.core.concurrent.DaemonThreadFactory;
import com.cheeseocean.im.common.core.concurrent.HashMix;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 网关多连接场景通用的分片周期批刷缓冲器。
 *
 * <p>按 key 哈希拆分为固定分片并并行扫描到期项，每个分片按固定切片上限分批提交并在失败时退避重试，
 * 消除 10 万连接单机场景下全表串行遍历与单次超大 Redis 批刷瓶颈。</p>
 */
public final class ShardedPeriodicBatchBuffer<T> {

    private static final long FAILURE_RETRY_DELAY_MS = 5_000L;

    private final int shardCount;
    private final int chunkSize;
    private final int batchLimit;
    private final List<ConcurrentHashMap<String, ScheduledEntry<T>>> shards;
    private final ExecutorService executor;
    private final Function<T, String> keyExtractor;
    private final Predicate<String> skipAndDropPredicate;
    private final Consumer<List<T>> chunkFlusher;
    private final Logger log;
    private final String failureLabel;

    public ShardedPeriodicBatchBuffer(
            String threadPrefix,
            int shardCount,
            int chunkSize,
            int batchLimit,
            Function<T, String> keyExtractor,
            Predicate<String> skipAndDropPredicate,
            Consumer<List<T>> chunkFlusher,
            Logger log,
            String failureLabel) {
        this.shardCount = Math.max(1, shardCount);
        this.chunkSize = Math.max(1, chunkSize);
        this.batchLimit = Math.max(1, batchLimit);
        this.keyExtractor = keyExtractor;
        this.skipAndDropPredicate = skipAndDropPredicate;
        this.chunkFlusher = chunkFlusher;
        this.log = log;
        this.failureLabel = failureLabel;
        this.shards = new ArrayList<>(this.shardCount);
        for (int i = 0; i < this.shardCount; i++) {
            this.shards.add(new ConcurrentHashMap<>());
        }
        this.executor = Executors.newFixedThreadPool(this.shardCount, new DaemonThreadFactory(threadPrefix));
    }

    /** 仅当条目不存在时写入目标到期时间，已存在时保留既有到期时刻并更新载荷。 */
    public void upsertKeepExistingDueAt(String key, T value, long dueAtIfAbsent) {
        shardFor(key).compute(key, (ignored, current) -> new ScheduledEntry<>(
                value,
                current == null ? dueAtIfAbsent : current.dueAtMillis()));
    }

    /** 写入或提前到期时刻（取较小值）并更新载荷。 */
    public void upsertEarlierDueAt(String key, T value, long candidateDueAt) {
        shardFor(key).compute(key, (ignored, current) -> new ScheduledEntry<>(
                value,
                current == null ? candidateDueAt : Math.min(current.dueAtMillis(), candidateDueAt)));
    }

    public void remove(String key) {
        if (key != null && !key.isBlank()) {
            shardFor(key).remove(key);
        }
    }

    public void flushDueAt(long nowMillis) {
        int perShardLimit = Math.max(1, (batchLimit + shardCount - 1) / shardCount);
        List<CompletableFuture<Void>> futures = new ArrayList<>(shardCount);
        for (ConcurrentHashMap<String, ScheduledEntry<T>> shard : shards) {
            if (shard.isEmpty()) {
                continue;
            }
            futures.add(CompletableFuture.runAsync(() -> flushShard(shard, nowMillis, perShardLimit), executor));
        }
        if (!futures.isEmpty()) {
            CompletableFuture.allOf(futures.toArray(new CompletableFuture<?>[0])).join();
        }
    }

    public int pendingCount() {
        int total = 0;
        for (ConcurrentHashMap<String, ScheduledEntry<T>> shard : shards) {
            total += shard.size();
        }
        return total;
    }

    public int countDueAt(long timestampMs) {
        int count = 0;
        for (ConcurrentHashMap<String, ScheduledEntry<T>> shard : shards) {
            for (ScheduledEntry<T> entry : shard.values()) {
                if (entry.dueAtMillis() <= timestampMs) {
                    count++;
                }
            }
        }
        return count;
    }

    public void shutdown() {
        executor.shutdown();
    }

    private void flushShard(ConcurrentHashMap<String, ScheduledEntry<T>> shard, long nowMillis, int shardLimit) {
        List<ScheduledEntry<T>> due = new ArrayList<>(Math.min(shardLimit, shard.size()));
        for (ScheduledEntry<T> entry : shard.values()) {
            String key = keyExtractor.apply(entry.payload());
            if (skipAndDropPredicate != null && skipAndDropPredicate.test(key)) {
                shard.remove(key, entry);
                continue;
            }
            if (entry.dueAtMillis() <= nowMillis) {
                due.add(entry);
                if (due.size() >= shardLimit) {
                    break;
                }
            }
        }
        if (due.isEmpty()) {
            return;
        }
        for (int start = 0; start < due.size(); start += chunkSize) {
            int end = Math.min(due.size(), start + chunkSize);
            List<ScheduledEntry<T>> chunk = due.subList(start, end);
            try {
                List<T> payloads = new ArrayList<>(chunk.size());
                for (ScheduledEntry<T> entry : chunk) {
                    payloads.add(entry.payload());
                }
                chunkFlusher.accept(payloads);
                for (ScheduledEntry<T> entry : chunk) {
                    shard.remove(keyExtractor.apply(entry.payload()), entry);
                }
            } catch (RuntimeException exception) {
                long retryAt = System.currentTimeMillis() + FAILURE_RETRY_DELAY_MS;
                for (ScheduledEntry<T> entry : chunk) {
                    shard.computeIfPresent(keyExtractor.apply(entry.payload()),
                            (ignored, current) -> current == entry
                                    ? new ScheduledEntry<>(current.payload(), retryAt)
                                    : current);
                }
                log.warn("event=periodic_batch_flush_failed buffer={} chunkSize={}",
                        failureLabel, chunk.size(), SafeLogSanitizer.sanitizeThrowable(exception));
            }
        }
    }

    private ConcurrentHashMap<String, ScheduledEntry<T>> shardFor(String key) {
        return shards.get(HashMix.shardIndex(key, shardCount));
    }

    private record ScheduledEntry<T>(T payload, long dueAtMillis) {
    }
}
