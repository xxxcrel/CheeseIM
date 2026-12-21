package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.storage.jdbc.history.JdbcMessageHistoryRepository;

import java.util.function.IntSupplier;

/**
 * 关系型存储过期数据清理入口，替代 Mongo TTL 索引按有界批次清理已完成扇出任务、旧版本日志、过期控制事件与过期历史映射。
 *
 * <p>各仓储依赖均允许为空，替换单个仓储实现不会连带禁用其余表的过期清理。</p>
 *
 * @author xxxcrel
 */
public class JdbcStorageRetentionCleaner {

    public static final int DEFAULT_BATCH_SIZE = 1_000;
    public static final long DEFAULT_MAX_DURATION_MILLIS = 15_000L;
    public static final long DEFAULT_MAPPING_RETENTION_MILLIS = 90L * 24 * 60 * 60 * 1000L;

    private final JdbcGroupFanoutJobStore groupFanoutJobStore;
    private final JdbcConversationVersionLogRepository versionLogRepository;
    private final JdbcConversationControlEventRepository controlEventRepository;
    private final JdbcMessageHistoryRepository historyRepository;
    private final long mappingRetentionMillis;

    public JdbcStorageRetentionCleaner(
            JdbcGroupFanoutJobStore groupFanoutJobStore,
            JdbcConversationVersionLogRepository versionLogRepository,
            JdbcConversationControlEventRepository controlEventRepository) {
        this(groupFanoutJobStore, versionLogRepository, controlEventRepository, null, DEFAULT_MAPPING_RETENTION_MILLIS);
    }

    public JdbcStorageRetentionCleaner(
            JdbcGroupFanoutJobStore groupFanoutJobStore,
            JdbcConversationVersionLogRepository versionLogRepository,
            JdbcConversationControlEventRepository controlEventRepository,
            JdbcMessageHistoryRepository historyRepository) {
        this(
                groupFanoutJobStore,
                versionLogRepository,
                controlEventRepository,
                historyRepository,
                DEFAULT_MAPPING_RETENTION_MILLIS);
    }

    public JdbcStorageRetentionCleaner(
            JdbcGroupFanoutJobStore groupFanoutJobStore,
            JdbcConversationVersionLogRepository versionLogRepository,
            JdbcConversationControlEventRepository controlEventRepository,
            JdbcMessageHistoryRepository historyRepository,
            long mappingRetentionMillis) {
        this.groupFanoutJobStore = groupFanoutJobStore;
        this.versionLogRepository = versionLogRepository;
        this.controlEventRepository = controlEventRepository;
        this.historyRepository = historyRepository;
        this.mappingRetentionMillis = Math.max(0L, mappingRetentionMillis);
    }

    public boolean hasHistoryRepository() {
        return historyRepository != null;
    }

    /**
     * 仅清理历史域过期幂等映射（供持有 history 域的节点独立抢锁执行，避免被无历史域节点饿死）。
     */
    public int cleanHistoryMappingsWithinBudget(long nowMillis, int batchSize, long maxDurationMillis) {
        long mappingCutoff = resolveMappingCutoff(nowMillis);
        if (mappingCutoff <= 0L) {
            return 0;
        }
        int limit = Math.max(1, batchSize);
        long deadlineNanos = System.nanoTime() + Math.max(100L, maxDurationMillis) * 1_000_000L;
        return drainTable(
                () -> historyRepository.deleteExpiredMappings(mappingCutoff, limit),
                limit,
                deadlineNanos);
    }

    /**
     * 仅清理业务域 3 张过期表（不包含历史映射表）。
     */
    public CleanupSummary cleanBusinessWithinBudget(
            long nowMillis,
            long versionLogRetentionMillis,
            int batchSize,
            long maxDurationMillis) {
        int limit = Math.max(1, batchSize);
        long overallDeadlineNanos = System.nanoTime() + Math.max(100L, maxDurationMillis) * 1_000_000L;
        long versionCutoff = nowMillis - Math.max(0L, versionLogRetentionMillis);

        long fanoutDeadline = tableDeadlineNanos(overallDeadlineNanos, 3);
        int totalFanout = drainTable(
                () -> groupFanoutJobStore == null ? 0 : groupFanoutJobStore.deleteExpiredCompleted(nowMillis, limit),
                limit,
                fanoutDeadline);

        long versionDeadline = tableDeadlineNanos(overallDeadlineNanos, 2);
        int totalVersionLogs = drainTable(
                () -> versionLogRepository == null ? 0 : versionLogRepository.deleteLogsCreatedBefore(versionCutoff, limit),
                limit,
                versionDeadline);

        int totalControlEvents = drainTable(
                () -> controlEventRepository == null ? 0 : controlEventRepository.deleteExpired(nowMillis, limit),
                limit,
                overallDeadlineNanos);
        return new CleanupSummary(totalFanout, totalVersionLogs, totalControlEvents, 0);
    }

    /**
     * 执行单批过期数据清理并返回各表删除行数。
     */
    public CleanupSummary cleanOnce(long nowMillis, long versionLogRetentionMillis) {
        return cleanOnce(nowMillis, versionLogRetentionMillis, DEFAULT_BATCH_SIZE);
    }

    public CleanupSummary cleanOnce(long nowMillis, long versionLogRetentionMillis, int batchSize) {
        int limit = Math.max(1, batchSize);
        int deletedFanoutJobs = groupFanoutJobStore == null
                ? 0
                : groupFanoutJobStore.deleteExpiredCompleted(nowMillis, limit);
        long versionCutoff = nowMillis - Math.max(0L, versionLogRetentionMillis);
        int deletedVersionLogs = versionLogRepository == null
                ? 0
                : versionLogRepository.deleteLogsCreatedBefore(versionCutoff, limit);
        int deletedControlEvents = controlEventRepository == null
                ? 0
                : controlEventRepository.deleteExpired(nowMillis, limit);
        long mappingCutoff = resolveMappingCutoff(nowMillis);
        int deletedMappings = mappingCutoff <= 0L
                ? 0
                : historyRepository.deleteExpiredMappings(mappingCutoff, limit);
        return new CleanupSummary(deletedFanoutJobs, deletedVersionLogs, deletedControlEvents, deletedMappings);
    }

    /**
     * 在给定时间预算内按有界批次循环清理积压过期数据，直到各表清空或达到时间上限。
     *
     * <p>时间预算在各表之间按剩余表数均分并结转未使用配额，防止单表积压饿死其余表的过期清理。</p>
     */
    public CleanupSummary cleanWithinBudget(
            long nowMillis,
            long versionLogRetentionMillis,
            int batchSize,
            long maxDurationMillis) {
        int limit = Math.max(1, batchSize);
        long nowNanos = System.nanoTime();
        long overallDeadlineNanos = nowNanos + Math.max(100L, maxDurationMillis) * 1_000_000L;
        long versionCutoff = nowMillis - Math.max(0L, versionLogRetentionMillis);
        long mappingCutoff = resolveMappingCutoff(nowMillis);
        int tables = mappingCutoff > 0L ? 4 : 3;

        long fanoutDeadline = tableDeadlineNanos(overallDeadlineNanos, tables);
        int totalFanout = drainTable(
                () -> groupFanoutJobStore == null ? 0 : groupFanoutJobStore.deleteExpiredCompleted(nowMillis, limit),
                limit,
                fanoutDeadline);

        long versionDeadline = tableDeadlineNanos(overallDeadlineNanos, tables - 1);
        int totalVersionLogs = drainTable(
                () -> versionLogRepository == null ? 0 : versionLogRepository.deleteLogsCreatedBefore(versionCutoff, limit),
                limit,
                versionDeadline);

        long controlDeadline = mappingCutoff <= 0L
                ? overallDeadlineNanos
                : tableDeadlineNanos(overallDeadlineNanos, 2);
        int totalControlEvents = drainTable(
                () -> controlEventRepository == null ? 0 : controlEventRepository.deleteExpired(nowMillis, limit),
                limit,
                controlDeadline);

        int totalMappings = 0;
        if (mappingCutoff > 0L) {
            totalMappings = drainTable(
                    () -> historyRepository.deleteExpiredMappings(mappingCutoff, limit),
                    limit,
                    overallDeadlineNanos);
        }
        return new CleanupSummary(totalFanout, totalVersionLogs, totalControlEvents, totalMappings);
    }

    private long resolveMappingCutoff(long nowMillis) {
        if (historyRepository == null || mappingRetentionMillis <= 0L) {
            return 0L;
        }
        long cutoff = nowMillis - mappingRetentionMillis;
        return cutoff > 0L ? cutoff : 0L;
    }

    private static long tableDeadlineNanos(long overallDeadlineNanos, int remainingTables) {
        long nowNanos = System.nanoTime();
        long remainingNanos = overallDeadlineNanos - nowNanos;
        if (remainingNanos <= 0L) {
            return nowNanos;
        }
        return nowNanos + Math.max(1L, remainingNanos / Math.max(1, remainingTables));
    }

    private static int drainTable(IntSupplier batchDeleter, int batchSize, long deadlineNanos) {
        int total = 0;
        while (System.nanoTime() < deadlineNanos) {
            int deleted = batchDeleter.getAsInt();
            total += deleted;
            if (deleted < batchSize) {
                break;
            }
        }
        return total;
    }

    public record CleanupSummary(
            int deletedFanoutJobs,
            int deletedVersionLogs,
            int deletedControlEvents,
            int deletedMappings
    ) {
        public CleanupSummary(int deletedFanoutJobs, int deletedVersionLogs, int deletedControlEvents) {
            this(deletedFanoutJobs, deletedVersionLogs, deletedControlEvents, 0);
        }

        public int totalDeleted() {
            return deletedFanoutJobs + deletedVersionLogs + deletedControlEvents + deletedMappings;
        }
    }
}
