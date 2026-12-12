package com.cheeseocean.im.storage.jdbc.business;

import java.util.Objects;

/**
 * 关系型业务域过期数据清理入口，替代 Mongo TTL 索引清理已完成扇出任务、旧版本日志与过期控制事件。
 *
 * @author xxxcrel
 */
public class JdbcStorageRetentionCleaner {

    private static final int DEFAULT_CONTROL_EVENT_CLEANUP_BATCH = 500;

    private final JdbcGroupFanoutJobStore groupFanoutJobStore;
    private final JdbcConversationVersionLogRepository versionLogRepository;
    private final JdbcConversationControlEventRepository controlEventRepository;

    public JdbcStorageRetentionCleaner(
            JdbcGroupFanoutJobStore groupFanoutJobStore,
            JdbcConversationVersionLogRepository versionLogRepository,
            JdbcConversationControlEventRepository controlEventRepository) {
        this.groupFanoutJobStore = Objects.requireNonNull(groupFanoutJobStore, "groupFanoutJobStore");
        this.versionLogRepository = Objects.requireNonNull(versionLogRepository, "versionLogRepository");
        this.controlEventRepository = Objects.requireNonNull(controlEventRepository, "controlEventRepository");
    }

    /**
     * 执行一次过期数据批量清理并返回各表删除行数。
     */
    public CleanupSummary cleanOnce(long nowMillis, long versionLogRetentionMillis) {
        int deletedFanoutJobs = groupFanoutJobStore.deleteExpiredCompleted(nowMillis);
        long versionCutoff = nowMillis - Math.max(0L, versionLogRetentionMillis);
        int deletedVersionLogs = versionLogRepository.deleteLogsCreatedBefore(versionCutoff);
        int deletedControlEvents = controlEventRepository.deleteExpired(nowMillis, DEFAULT_CONTROL_EVENT_CLEANUP_BATCH);
        return new CleanupSummary(deletedFanoutJobs, deletedVersionLogs, deletedControlEvents);
    }

    public record CleanupSummary(
            int deletedFanoutJobs,
            int deletedVersionLogs,
            int deletedControlEvents
    ) {
    }
}
