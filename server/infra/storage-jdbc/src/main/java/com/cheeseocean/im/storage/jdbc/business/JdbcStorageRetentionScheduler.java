package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.core.logging.CommonLoggers;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;

import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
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

    private final JdbcStorageRetentionCleaner cleaner;
    private final MeterRegistry meterRegistry;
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
        this.cleaner = Objects.requireNonNull(cleaner, "cleaner");
        this.meterRegistry = meterRegistry;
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
        scheduler.scheduleWithFixedDelay(
                this::runCycleSafely,
                intervalMillis,
                intervalMillis,
                TimeUnit.MILLISECONDS);
    }

    /**
     * 执行一轮受控过期清理（支持测试直接触发）。
     */
    public JdbcStorageRetentionCleaner.CleanupSummary runCycleSafely() {
        if (!running.compareAndSet(false, true)) {
            return new JdbcStorageRetentionCleaner.CleanupSummary(0, 0, 0);
        }
        long startNanos = System.nanoTime();
        try {
            JdbcStorageRetentionCleaner.CleanupSummary summary = cleaner.cleanWithinBudget(
                    System.currentTimeMillis(),
                    versionLogRetentionMillis,
                    batchSize,
                    maxDurationMillis);
            recordMetrics(summary, System.nanoTime() - startNanos);
            if (summary.totalDeleted() > 0) {
                CommonLoggers.POSTMASTER.info(
                        "JDBC retention cleanup completed: fanoutJobs={}, versionLogs={}, controlEvents={}",
                        summary.deletedFanoutJobs(),
                        summary.deletedVersionLogs(),
                        summary.deletedControlEvents());
            }
            return summary;
        } catch (RuntimeException ex) {
            CommonLoggers.POSTMASTER.warn("JDBC retention cleanup failed", ex);
            return new JdbcStorageRetentionCleaner.CleanupSummary(0, 0, 0);
        } finally {
            running.set(false);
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
