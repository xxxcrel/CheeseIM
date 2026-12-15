package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.store.lock.DistributedLeaseLock;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 关系型业务域过期数据定时清理调度器（替代 Mongo TTL 后台线程）。
 *
 * <p>基于独立守护线程按固定延迟驱动 {@link JdbcStorageRetentionCleaner#cleanWithinBudget}，
 * 避免依赖宿主应用开启 {@code @EnableScheduling}，并在容器销毁时优雅停止。</p>
 *
 * @author xxxcrel
 */
public class JdbcStorageRetentionScheduler implements InitializingBean, DisposableBean {

    private static final String METRIC_DELETED = "cheeseim_storage_retention_deleted_total";
    private static final String METRIC_DURATION = "cheeseim_storage_retention_duration_seconds";
    private static final String RETENTION_LOCK_KEY = "cheese_im:lock:jdbc_storage_retention";
    private static final String HISTORY_RETENTION_LOCK_KEY = "cheese_im:lock:jdbc_history_retention";

    private final JdbcStorageRetentionCleaner cleaner;
    private final MeterRegistry meterRegistry;
    private final DistributedLeaseLock leaseLock;
    private final boolean enabled;
    private final long intervalMillis;
    private final int batchSize;
    private final long maxDurationMillis;
    private final long versionLogRetentionMillis;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile ScheduledExecutorService executor;

    public JdbcStorageRetentionScheduler(
            JdbcStorageRetentionCleaner cleaner,
            MeterRegistry meterRegistry,
            boolean enabled,
            long intervalMillis,
            int batchSize,
            long maxDurationMillis,
            long versionLogRetentionMillis) {
        this(cleaner, meterRegistry, null, enabled, intervalMillis, batchSize, maxDurationMillis, versionLogRetentionMillis);
    }

    public JdbcStorageRetentionScheduler(
            JdbcStorageRetentionCleaner cleaner,
            MeterRegistry meterRegistry,
            DistributedLeaseLock leaseLock,
            boolean enabled,
            long intervalMillis,
            int batchSize,
            long maxDurationMillis,
            long versionLogRetentionMillis) {
        this.cleaner = Objects.requireNonNull(cleaner, "cleaner");
        this.meterRegistry = meterRegistry;
        this.leaseLock = leaseLock;
        this.enabled = enabled;
        this.intervalMillis = Math.max(5_000L, intervalMillis);
        this.batchSize = Math.max(1, batchSize);
        this.maxDurationMillis = Math.max(100L, maxDurationMillis);
        this.versionLogRetentionMillis = Math.max(0L, versionLogRetentionMillis);
    }

    @Override
    public void afterPropertiesSet() {
        if (!enabled) {
            return;
        }
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "cheeseim-jdbc-retention");
            thread.setDaemon(true);
            return thread;
        });
        this.executor = scheduler;
        // 多副本同时启动时错开首次清理触发时间，降低数据库瞬时锁竞争。
        long initialDelayMillis = ThreadLocalRandom.current().nextLong(
                Math.max(1L, intervalMillis / 2L),
                intervalMillis + 1L);
        scheduler.scheduleWithFixedDelay(
                this::runCycleSafely,
                initialDelayMillis,
                intervalMillis,
                TimeUnit.MILLISECONDS);
    }

    /**
     * 执行一轮受控过期清理（支持测试直接触发）。
     */
    public JdbcStorageRetentionCleaner.CleanupSummary runCycleSafely() {
        if (!running.compareAndSet(false, true)) {
            return new JdbcStorageRetentionCleaner.CleanupSummary(0, 0, 0, 0);
        }
        long startNanos = System.nanoTime();
        long nowMillis = System.currentTimeMillis();
        int deletedFanout = 0;
        int deletedVersionLogs = 0;
        int deletedControlEvents = 0;
        int deletedMappings = 0;
        try {
            // 业务域与历史映射域拆分为两把独立租约锁，防止无历史域的 business/postman 节点抢锁饿死 im_message_id_mapping 清理。
            boolean hasHistory = cleaner.hasHistoryRepository();
            String businessLockOwner = tryAcquireLock(RETENTION_LOCK_KEY);
            if (leaseLock == null || businessLockOwner != null) {
                try {
                    JdbcStorageRetentionCleaner.CleanupSummary bizSummary = hasHistory
                            ? cleaner.cleanBusinessWithinBudget(
                                    nowMillis, versionLogRetentionMillis, batchSize, maxDurationMillis)
                            : cleaner.cleanWithinBudget(
                                    nowMillis, versionLogRetentionMillis, batchSize, maxDurationMillis);
                    deletedFanout = bizSummary.deletedFanoutJobs();
                    deletedVersionLogs = bizSummary.deletedVersionLogs();
                    deletedControlEvents = bizSummary.deletedControlEvents();
                } finally {
                    releaseLock(RETENTION_LOCK_KEY, businessLockOwner);
                }
            }
            if (hasHistory) {
                String historyLockOwner = tryAcquireLock(HISTORY_RETENTION_LOCK_KEY);
                if (leaseLock == null || historyLockOwner != null) {
                    try {
                        deletedMappings = cleaner.cleanHistoryMappingsWithinBudget(
                                nowMillis, batchSize, maxDurationMillis);
                    } finally {
                        releaseLock(HISTORY_RETENTION_LOCK_KEY, historyLockOwner);
                    }
                }
            }
            JdbcStorageRetentionCleaner.CleanupSummary summary = new JdbcStorageRetentionCleaner.CleanupSummary(
                    deletedFanout, deletedVersionLogs, deletedControlEvents, deletedMappings);
            recordMetrics(summary, System.nanoTime() - startNanos);
            if (summary.totalDeleted() > 0) {
                CommonLoggers.POSTMASTER.info(
                        "JDBC retention cleanup completed: fanoutJobs={}, versionLogs={}, controlEvents={}, mappings={}",
                        summary.deletedFanoutJobs(),
                        summary.deletedVersionLogs(),
                        summary.deletedControlEvents(),
                        summary.deletedMappings());
            }
            return summary;
        } catch (RuntimeException ex) {
            CommonLoggers.POSTMASTER.warn("JDBC retention cleanup failed", ex);
            return new JdbcStorageRetentionCleaner.CleanupSummary(0, 0, 0, 0);
        } finally {
            running.set(false);
        }
    }

    private String tryAcquireLock(String lockKey) {
        if (leaseLock == null) {
            return null;
        }
        long leaseMillis = Math.max(15_000L, maxDurationMillis * 2L);
        Optional<String> acquired = leaseLock.tryAcquire(lockKey, leaseMillis);
        return acquired.orElse(null);
    }

    private void releaseLock(String lockKey, String lockOwner) {
        if (leaseLock != null && lockOwner != null) {
            leaseLock.release(lockKey, lockOwner);
        }
    }

    private void recordMetrics(JdbcStorageRetentionCleaner.CleanupSummary summary, long elapsedNanos) {
        if (meterRegistry == null) {
            return;
        }
        if (summary.deletedFanoutJobs() > 0) {
            meterRegistry.counter(METRIC_DELETED, "table", "im_group_fanout_job")
                    .increment(summary.deletedFanoutJobs());
        }
        if (summary.deletedVersionLogs() > 0) {
            meterRegistry.counter(METRIC_DELETED, "table", "im_conversation_version_log")
                    .increment(summary.deletedVersionLogs());
        }
        if (summary.deletedControlEvents() > 0) {
            meterRegistry.counter(METRIC_DELETED, "table", "im_control_event")
                    .increment(summary.deletedControlEvents());
        }
        if (summary.deletedMappings() > 0) {
            meterRegistry.counter(METRIC_DELETED, "table", "im_message_id_mapping")
                    .increment(summary.deletedMappings());
        }
        Timer.builder(METRIC_DURATION)
                .register(meterRegistry)
                .record(elapsedNanos, TimeUnit.NANOSECONDS);
    }

    @Override
    public void destroy() {
        ScheduledExecutorService scheduler = this.executor;
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }
}
