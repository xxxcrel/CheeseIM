package com.cheeseocean.im.postdepot.service;

import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.store.lock.DistributedLeaseLock;
import com.cheeseocean.im.postdepot.config.MediaProperties;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.Objects;
import java.util.Optional;

/**
 * 媒体后台定时任务调度器：驱动异步缩略图 Worker、过期会话与孤儿附件清理以及数据库-对象存储一致性对账。
 *
 * <p>低频全局清理与对账任务通过 {@link DistributedLeaseLock} 避免多副本重复扫描；
 * 异步任务 Worker 依赖数据库原子租约认领，天然支持多实例并发水平扩展。</p>
 *
 * @author xxxcrel
 */
public class MediaBackgroundScheduler {

    private static final String CLEANUP_LOCK_KEY = "im:media:cleanup:lock";
    private static final String RECONCILE_LOCK_KEY = "im:media:reconcile:lock";
    private static final long LOCK_LEASE_MILLIS = 55_000L;

    private final MediaTaskWorkerService taskWorkerService;
    private final MediaOrphanCleanupService orphanCleanupService;
    private final MediaReconciliationService reconciliationService;
    private final MediaProperties mediaProperties;
    private final DistributedLeaseLock distributedLeaseLock;

    public MediaBackgroundScheduler(
            MediaTaskWorkerService taskWorkerService,
            MediaOrphanCleanupService orphanCleanupService,
            MediaReconciliationService reconciliationService,
            MediaProperties mediaProperties,
            DistributedLeaseLock distributedLeaseLock) {
        this.taskWorkerService = Objects.requireNonNull(taskWorkerService, "taskWorkerService");
        this.orphanCleanupService = Objects.requireNonNull(orphanCleanupService, "orphanCleanupService");
        this.reconciliationService = Objects.requireNonNull(reconciliationService, "reconciliationService");
        this.mediaProperties = Objects.requireNonNull(mediaProperties, "mediaProperties");
        this.distributedLeaseLock = distributedLeaseLock;
    }

    /**
     * 轮询并执行到期异步媒体任务（缩略图生成等）。
     */
    @Scheduled(fixedDelayString = "${cheeseim.media.worker.poll-interval-ms:5000}")
    public void pollMediaTasks() {
        if (!mediaProperties.getWorker().isEnabled()) {
            return;
        }
        try {
            taskWorkerService.processDueTasks(System.currentTimeMillis());
        } catch (RuntimeException ex) {
            CommonLoggers.POSTDEPOT.warn("Media async task poll failed", ex);
        }
    }

    /**
     * 定期中止过期上传会话、清理失败/过期物理对象以及超过宽限期的未引用聊天附件。
     */
    @Scheduled(fixedDelayString = "${cheeseim.media.cleanup.interval-ms:60000}")
    public void runCleanup() {
        if (!mediaProperties.getCleanup().isEnabled()) {
            return;
        }
        runWithOptionalLease(CLEANUP_LOCK_KEY, () -> {
            long now = System.currentTimeMillis();
            orphanCleanupService.expireOpenUploadSessions(now);
            orphanCleanupService.purgeExpiredOrFailedObjects(now);
            reconciliationService.purgeUnreferencedChatAttachments(now);
        });
    }

    /**
     * 定期执行数据库与对象存储一致性抽检对账，输出漂移指标。
     */
    @Scheduled(fixedDelayString = "${cheeseim.media.reconcile.interval-ms:300000}")
    public void runReconciliation() {
        if (!mediaProperties.getReconcile().isEnabled()) {
            return;
        }
        runWithOptionalLease(RECONCILE_LOCK_KEY, () ->
                reconciliationService.reconcileAvailableObjects(System.currentTimeMillis()));
    }

    private void runWithOptionalLease(String lockKey, Runnable task) {
        if (distributedLeaseLock == null) {
            try {
                task.run();
            } catch (RuntimeException ex) {
                CommonLoggers.POSTDEPOT.warn("Media scheduled job failed: lockKey={}", lockKey, ex);
            }
            return;
        }
        Optional<String> token = Optional.empty();
        try {
            token = distributedLeaseLock.tryAcquire(lockKey, LOCK_LEASE_MILLIS);
            if (token.isEmpty()) {
                return;
            }
            task.run();
        } catch (RuntimeException ex) {
            CommonLoggers.POSTDEPOT.warn("Media scheduled job failed: lockKey={}", lockKey, ex);
        } finally {
            token.ifPresent(owner -> {
                try {
                    distributedLeaseLock.release(lockKey, owner);
                } catch (RuntimeException ex) {
                    CommonLoggers.POSTDEPOT.warn("Failed to release media scheduler lease: lockKey={}", lockKey, ex);
                }
            });
        }
    }
}
