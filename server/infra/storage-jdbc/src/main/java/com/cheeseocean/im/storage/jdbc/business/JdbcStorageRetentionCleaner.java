package com.cheeseocean.im.storage.jdbc.business;

/**
 * 关系型业务域过期数据清理入口，替代 Mongo TTL 索引按有界批次清理已完成扇出任务、旧版本日志与过期控制事件。
 *
 * <p>各仓储依赖均允许为空，替换单个仓储实现不会连带禁用其余表的过期清理。</p>
 *
 * @author xxxcrel
 */
public class JdbcStorageRetentionCleaner {

    public static final int DEFAULT_BATCH_SIZE = 500;
    public static final long DEFAULT_MAX_DURATION_MILLIS = 5_000L;

    private final JdbcGroupFanoutJobStore groupFanoutJobStore;
    private final JdbcConversationVersionLogRepository versionLogRepository;
    private final JdbcConversationControlEventRepository controlEventRepository;

    public JdbcStorageRetentionCleaner(
            JdbcGroupFanoutJobStore groupFanoutJobStore,
            JdbcConversationVersionLogRepository versionLogRepository,
            JdbcConversationControlEventRepository controlEventRepository) {
        this.groupFanoutJobStore = groupFanoutJobStore;
        this.versionLogRepository = versionLogRepository;
        this.controlEventRepository = controlEventRepository;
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
        return new CleanupSummary(deletedFanoutJobs, deletedVersionLogs, deletedControlEvents);
    }

    /**
     * 在给定时间预算内按有界批次循环清理积压过期数据，直到各表清空或达到时间上限。
     *
     * <p>时间预算在三张表之间按剩余表数均分并结转未使用配额，防止单表积压饿死其余表的过期清理。</p>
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
        return new CleanupSummary(totalFanout, totalVersionLogs, totalControlEvents);
    }

    private static long tableDeadlineNanos(long overallDeadlineNanos, int remainingTables) {
        long nowNanos = System.nanoTime();
        long remainingNanos = overallDeadlineNanos - nowNanos;
        if (remainingNanos <= 0L) {
            return nowNanos;
        }
        return nowNanos + Math.max(1L, remainingNanos / Math.max(1, remainingTables));
    }

    private static int drainTable(java.util.function.IntSupplier batchDeleter, int batchSize, long deadlineNanos) {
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
            int deletedControlEvents
    ) {
        public int totalDeleted() {
            return deletedFanoutJobs + deletedVersionLogs + deletedControlEvents;
        }
    }
}
