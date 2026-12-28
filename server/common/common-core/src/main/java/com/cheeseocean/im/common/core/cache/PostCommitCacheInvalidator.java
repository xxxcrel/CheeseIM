package com.cheeseocean.im.common.core.cache;

import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.node.DrainParticipant;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * 数据库提交后缓存失效隔离与有界重试补偿器。
 *
 * <p>设计约束：
 * <ul>
 *     <li>仅在持久化提交成功后执行，任何缓存异常绝不向上抛出，避免假装回滚已提交业务或诱导调用方重做非幂等写；</li>
 *     <li>同一批次内按缓存区域逐项隔离执行，首个区域失败不阻断其余区域失效；</li>
 *     <li>失败键按 {@code (region, key)} 合并进入有界内存补偿队列，按指数退避重试并上报低基数指标；</li>
 *     <li>达到容量上限时丢弃新键并记录 {@code dropped} 指标，由各缓存区域有限 TTL 兜底最终收敛。</li>
 * </ul>
 *
 * @author xxxcrel
 */
public class PostCommitCacheInvalidator implements AutoCloseable, DrainParticipant {

    private static final Logger log = LoggerFactory.getLogger(PostCommitCacheInvalidator.class);

    public static final int DEFAULT_MAX_PENDING_KEYS = 10_000;
    public static final int DEFAULT_MAX_RETRIES = 20;
    public static final long DEFAULT_BASE_DELAY_MILLIS = 500L;
    public static final long DEFAULT_MAX_DELAY_MILLIS = 30_000L;
    public static final long DEFAULT_POLL_INTERVAL_MILLIS = 500L;

    private final int maxPendingKeys;
    private final int maxRetries;
    private final long baseDelayMillis;
    private final long maxDelayMillis;
    private final LongSupplier clockMillis;
    private final ConcurrentHashMap<TaskKey, PendingEviction> pendingTasks = new ConcurrentHashMap<>();
    private final AtomicLong generationCounter = new AtomicLong();
    private final AtomicLong oldestQueuedAtMillis = new AtomicLong(0L);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ScheduledExecutorService scheduler;

    public PostCommitCacheInvalidator() {
        this(DEFAULT_MAX_PENDING_KEYS, DEFAULT_MAX_RETRIES, DEFAULT_BASE_DELAY_MILLIS,
                DEFAULT_MAX_DELAY_MILLIS, DEFAULT_POLL_INTERVAL_MILLIS, System::currentTimeMillis, true);
    }

    /**
     * 无后台线程的本地补偿实例，供单元测试或手工驱动 {@link #drainDue()} 使用。
     */
    public static PostCommitCacheInvalidator manual() {
        return new PostCommitCacheInvalidator(DEFAULT_MAX_PENDING_KEYS, DEFAULT_MAX_RETRIES,
                DEFAULT_BASE_DELAY_MILLIS, DEFAULT_MAX_DELAY_MILLIS, System::currentTimeMillis, false);
    }

    public PostCommitCacheInvalidator(
            int maxPendingKeys,
            int maxRetries,
            long baseDelayMillis,
            long maxDelayMillis,
            LongSupplier clockMillis,
            boolean startScheduler) {
        this(maxPendingKeys, maxRetries, baseDelayMillis, maxDelayMillis,
                DEFAULT_POLL_INTERVAL_MILLIS, clockMillis, startScheduler);
    }

    public PostCommitCacheInvalidator(
            int maxPendingKeys,
            int maxRetries,
            long baseDelayMillis,
            long maxDelayMillis,
            long pollIntervalMillis,
            LongSupplier clockMillis,
            boolean startScheduler) {
        this.maxPendingKeys = Math.max(1, maxPendingKeys);
        this.maxRetries = Math.max(1, maxRetries);
        this.baseDelayMillis = Math.max(1L, baseDelayMillis);
        this.maxDelayMillis = Math.max(this.baseDelayMillis, maxDelayMillis);
        this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
        if (startScheduler) {
            long interval = Math.max(10L, pollIntervalMillis);
            this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "post-commit-cache-invalidator");
                thread.setDaemon(true);
                return thread;
            });
            this.scheduler.scheduleWithFixedDelay(this::drainDueSafely, interval, interval, TimeUnit.MILLISECONDS);
        } else {
            this.scheduler = null;
        }
    }

    /**
     * 创建一次提交后多区域失效计划。
     */
    public Batch batch() {
        return new Batch(this);
    }

    /**
     * 提交后失效单个缓存键；失败时隔离异常并登记有界重试补偿。
     */
    public void evict(CacheInvalidationRegion region, String key) {
        if (region == null || key == null || key.isBlank()) {
            return;
        }
        String regionName = regionName(region);
        try {
            region.evict(key);
            ImMetrics.cacheInvalidation(regionName, "succeeded");
        } catch (RuntimeException ex) {
            ImMetrics.cacheInvalidation(regionName, "failed");
            log.warn("event=cache_invalidation_evict_failed region={} key={} exception={}",
                    regionName, key, SafeLogSanitizer.exceptionSummary(ex));
            enqueueForRetry(region, regionName, List.of(key));
        }
    }

    /**
     * 提交后批量失效同一区域的多个缓存键；失败时隔离异常并逐键登记重试补偿。
     */
    public void evictAll(CacheInvalidationRegion region, Collection<String> keys) {
        if (region == null || keys == null || keys.isEmpty()) {
            return;
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String key : keys) {
            if (key != null && !key.isBlank()) {
                normalized.add(key);
            }
        }
        if (normalized.isEmpty()) {
            return;
        }
        if (normalized.size() == 1) {
            evict(region, normalized.iterator().next());
            return;
        }
        String regionName = regionName(region);
        try {
            region.evictAll(normalized);
            ImMetrics.cacheInvalidation(regionName, "succeeded");
        } catch (RuntimeException ex) {
            ImMetrics.cacheInvalidation(regionName, "failed");
            log.warn("event=cache_invalidation_evict_all_failed region={} count={} exception={}",
                    regionName, normalized.size(), SafeLogSanitizer.exceptionSummary(ex));
            enqueueForRetry(region, regionName, normalized);
        }
    }

    /**
     * 执行当前已到期的补偿重试任务，返回本次成功恢复的键数量。
     */
    public int drainDue() {
        return drain(false);
    }

    /**
     * 立即尝试清理全部待补偿键（用于优雅停机或运维手动触发），返回成功恢复的键数量。
     */
    public int drainAllNow() {
        return drain(true);
    }

    public int pendingCount() {
        return pendingTasks.size();
    }

    @Override
    public String name() {
        return OpsConstants.DRAIN_POST_COMMIT_CACHE_INVALIDATOR;
    }

    @Override
    public int order() {
        return 200;
    }

    @Override
    public void awaitFlush(Duration timeout) {
        drainAllNow();
    }

    private int drain(boolean forceAll) {
        if (pendingTasks.isEmpty()) {
            publishBacklogMetrics();
            return 0;
        }
        long now = clockMillis.getAsLong();
        int succeeded = 0;
        // 按 region 聚合就绪重试 key 批量失效，避免 10k 积压逐条同步删键耗费数小时。
        Map<CacheInvalidationRegion, List<Map.Entry<TaskKey, PendingEviction>>> dueByRegion =
                new LinkedHashMap<>();
        for (Map.Entry<TaskKey, PendingEviction> entry : pendingTasks.entrySet()) {
            PendingEviction task = entry.getValue();
            if (task == null || (!forceAll && now < task.nextRetryAtMillis)) {
                continue;
            }
            dueByRegion.computeIfAbsent(task.region, ignored -> new ArrayList<>()).add(entry);
        }
        for (Map.Entry<CacheInvalidationRegion, List<Map.Entry<TaskKey, PendingEviction>>> regionGroup
                : dueByRegion.entrySet()) {
            CacheInvalidationRegion region = regionGroup.getKey();
            List<Map.Entry<TaskKey, PendingEviction>> entries = regionGroup.getValue();
            if (entries.size() > 1) {
                List<String> keys = new ArrayList<>(entries.size());
                for (Map.Entry<TaskKey, PendingEviction> item : entries) {
                    keys.add(item.getKey().cacheKey);
                }
                try {
                    region.evictAll(keys);
                    for (Map.Entry<TaskKey, PendingEviction> item : entries) {
                        if (pendingTasks.remove(item.getKey(), item.getValue())) {
                            ImMetrics.cacheInvalidation(item.getKey().regionName, "retry_succeeded");
                            succeeded++;
                        }
                    }
                    continue;
                } catch (RuntimeException batchEx) {
                    // Redis 抖动或宕机导致整批失效异常时，直接推进整批退避状态而不退化为万级串行单 key evict 卡死调度线程。
                    for (Map.Entry<TaskKey, PendingEviction> item : entries) {
                        recordEvictionFailure(item.getKey(), item.getValue(), batchEx);
                    }
                    continue;
                }
            }
            for (Map.Entry<TaskKey, PendingEviction> entry : entries) {
                TaskKey taskKey = entry.getKey();
                PendingEviction task = entry.getValue();
                try {
                    task.region.evict(taskKey.cacheKey);
                    if (pendingTasks.remove(taskKey, task)) {
                        ImMetrics.cacheInvalidation(taskKey.regionName, "retry_succeeded");
                        succeeded++;
                    }
                } catch (RuntimeException ex) {
                    recordEvictionFailure(taskKey, task, ex);
                }
            }
        }
        publishBacklogMetrics();
        return succeeded;
    }

    private void recordEvictionFailure(TaskKey taskKey, PendingEviction task, RuntimeException ex) {
        int nextAttempts = task.attempts + 1;
        if (nextAttempts >= maxRetries) {
            if (pendingTasks.remove(taskKey, task)) {
                ImMetrics.cacheInvalidation(taskKey.regionName, "exhausted");
                log.error("event=cache_invalidation_retries_exhausted region={} key={} attempts={}",
                        taskKey.regionName, taskKey.cacheKey, nextAttempts,
                        SafeLogSanitizer.sanitizeThrowable(ex));
            }
            return;
        }
        long backoff = computeBackoff(nextAttempts);
        PendingEviction updated = new PendingEviction(
                task.region,
                task.queuedAtMillis,
                clockMillis.getAsLong() + backoff,
                nextAttempts,
                task.generation);
        if (pendingTasks.replace(taskKey, task, updated)) {
            ImMetrics.cacheInvalidation(taskKey.regionName, "retry_failed");
        }
    }

    private void enqueueForRetry(CacheInvalidationRegion region, String regionName, Collection<String> keys) {
        long now = clockMillis.getAsLong();
        for (String key : keys) {
            TaskKey taskKey = new TaskKey(regionName, key);
            PendingEviction existing = pendingTasks.get(taskKey);
            if (existing != null) {
                PendingEviction refreshed = new PendingEviction(
                        region,
                        existing.queuedAtMillis,
                        now + baseDelayMillis,
                        0,
                        generationCounter.incrementAndGet());
                pendingTasks.put(taskKey, refreshed);
                ImMetrics.cacheInvalidation(regionName, "retry_scheduled");
                continue;
            }
            if (pendingTasks.size() >= maxPendingKeys) {
                ImMetrics.cacheInvalidation(regionName, "dropped");
                log.error("event=cache_invalidation_backlog_full maxPendingKeys={} region={} key={}",
                        maxPendingKeys, regionName, key);
                continue;
            }
            PendingEviction created = new PendingEviction(
                    region,
                    now,
                    now + baseDelayMillis,
                    0,
                    generationCounter.incrementAndGet());
            PendingEviction previous = pendingTasks.putIfAbsent(taskKey, created);
            if (previous != null) {
                pendingTasks.put(taskKey, new PendingEviction(
                        region,
                        previous.queuedAtMillis,
                        now + baseDelayMillis,
                        0,
                        generationCounter.incrementAndGet()));
            } else {
                oldestQueuedAtMillis.accumulateAndGet(now, (cur, incoming) ->
                        cur == 0L ? incoming : Math.min(cur, incoming));
            }
            ImMetrics.cacheInvalidation(regionName, "retry_scheduled");
        }
        // 请求线程只执行 O(1) 指标上报，避免在 Redis 故障高峰遍历整张待重试表导致 O(N²) 放大。
        ImMetrics.cacheInvalidationBacklog(pendingTasks.size(), oldestQueuedAtMillis.get());
    }

    private long computeBackoff(int attempt) {
        int shift = Math.min(Math.max(0, attempt - 1), 20);
        long delay = baseDelayMillis * (1L << shift);
        return Math.min(maxDelayMillis, Math.max(baseDelayMillis, delay));
    }

    private void publishBacklogMetrics() {
        long depth = pendingTasks.size();
        long oldest = 0L;
        if (depth > 0) {
            long minQueued = Long.MAX_VALUE;
            for (PendingEviction task : pendingTasks.values()) {
                if (task.queuedAtMillis > 0 && task.queuedAtMillis < minQueued) {
                    minQueued = task.queuedAtMillis;
                }
            }
            if (minQueued != Long.MAX_VALUE) {
                oldest = minQueued;
            }
        }
        oldestQueuedAtMillis.set(oldest);
        ImMetrics.cacheInvalidationBacklog(depth, oldest);
    }

    private void drainDueSafely() {
        try {
            drainDue();
        } catch (Throwable throwable) {
            log.warn("event=cache_invalidation_drain_failed exception={}",
                    SafeLogSanitizer.exceptionSummary(throwable));
        }
    }

    private static String regionName(CacheInvalidationRegion region) {
        String name = region.name();
        return name == null || name.isBlank() ? region.getClass().getSimpleName() : name;
    }

    @Override
    @PreDestroy
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            drainAllNow();
        } catch (RuntimeException ignored) {
            // 停机阶段尽力刷空，不阻断应用退出。
        }
        if (scheduler != null) {
            scheduler.shutdown();
            try {
                if (!scheduler.awaitTermination(2, TimeUnit.SECONDS)) {
                    scheduler.shutdownNow();
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                scheduler.shutdownNow();
            }
        }
    }

    /**
     * 多区域提交后失效批次。每个区域按登记顺序独立执行，互不短路。
     */
    public static final class Batch {

        private final PostCommitCacheInvalidator invalidator;
        private final List<RegionEviction> entries = new ArrayList<>();

        private Batch(PostCommitCacheInvalidator invalidator) {
            this.invalidator = invalidator;
        }

        public Batch evict(CacheInvalidationRegion region, String key) {
            if (region != null && key != null && !key.isBlank()) {
                entries.add(new RegionEviction(region, List.of(key)));
            }
            return this;
        }

        public Batch evictAll(CacheInvalidationRegion region, Collection<String> keys) {
            if (region != null && keys != null && !keys.isEmpty()) {
                entries.add(new RegionEviction(region, keys));
            }
            return this;
        }

        public void execute() {
            for (RegionEviction entry : entries) {
                invalidator.evictAll(entry.region, entry.keys);
            }
        }
    }

    private record RegionEviction(CacheInvalidationRegion region, Collection<String> keys) {
    }

    private record TaskKey(String regionName, String cacheKey) {
    }

    private record PendingEviction(
            CacheInvalidationRegion region,
            long queuedAtMillis,
            long nextRetryAtMillis,
            int attempts,
            long generation) {
    }
}
