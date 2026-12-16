package com.cheeseocean.im.common.core.business.repository;

import com.cheeseocean.im.common.api.media.MediaObjectStatus;
import com.cheeseocean.im.common.api.media.MediaTaskType;
import com.cheeseocean.im.common.api.media.MediaVariantType;
import com.cheeseocean.im.common.core.business.model.MediaObject;
import com.cheeseocean.im.common.core.business.model.MediaTask;
import com.cheeseocean.im.common.core.business.model.MediaUploadSession;
import com.cheeseocean.im.common.core.business.model.MediaVariant;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 媒体对象与上传会话业务域持久化端口（复用 BUSINESS 存储域，不泄漏存储驱动类型）。
 *
 * @author xxxcrel
 */
public interface MediaRepository {

    void saveObject(MediaObject mediaObject);

    Optional<MediaObject> findObjectById(String mediaId);

    List<MediaObject> findObjectsByIds(Collection<String> mediaIds);

    void updateObject(MediaObject mediaObject);

    /**
     * 查询指定状态集合下更新时间早于 {@code updatedBeforeMs} 的有界媒体对象批次，供孤儿清理调度消费。
     */
    List<MediaObject> findObjectsByStatusesUpdatedBefore(
            Collection<MediaObjectStatus> statuses,
            long updatedBeforeMs,
            int limit);

    void saveUploadSession(MediaUploadSession session);

    Optional<MediaUploadSession> findUploadSessionById(String uploadId);

    Optional<MediaUploadSession> findUploadSessionByMediaId(String mediaId);

    void updateUploadSession(MediaUploadSession session);

    /**
     * 查询过期时间早于 {@code nowMillis} 的有界 OPEN 上传会话批次，供定时中止 Multipart 与状态收敛。
     */
    List<MediaUploadSession> findExpiredOpenSessions(long nowMillis, int limit);

    /**
     * 持久化或更新媒体衍生版本（按 {@code (mediaId, variantType)} 唯一）。
     */
    default void saveVariant(MediaVariant variant) {
    }

    /**
     * 按媒体 ID 与衍生版本类型查询衍生对象。
     */
    default Optional<MediaVariant> findVariant(String mediaId, MediaVariantType variantType) {
        return Optional.empty();
    }

    /**
     * 批量查询多个媒体的全部衍生版本。
     */
    default List<MediaVariant> findVariantsByMediaIds(Collection<String> mediaIds) {
        return List.of();
    }

    /**
     * 更新衍生版本状态与元信息。
     */
    default void updateVariant(MediaVariant variant) {
    }

    /**
     * 按 {@code (mediaId, taskType)} 幂等入队异步处理任务；已存在时静默跳过并返回 {@code false}。
     */
    default boolean saveTaskIfAbsent(MediaTask task) {
        return false;
    }

    /**
     * 按媒体 ID 与任务类型查询任务记录。
     */
    default Optional<MediaTask> findTaskByMediaIdAndType(String mediaId, MediaTaskType taskType) {
        return Optional.empty();
    }

    /**
     * 认领一批到期可执行任务（包含到期的 PENDING/FAILED 任务与租约过期的 RUNNING 任务），写入 {@code leaseOwner} 与 {@code leaseExpiresAt}。
     */
    default List<MediaTask> claimDueTasks(long nowMillis, String leaseOwner, long leaseExpiresAt, int limit) {
        return List.of();
    }

    /**
     * 更新异步处理任务状态、重试次数、下次执行时间与最近错误。
     */
    default void updateTask(MediaTask task) {
    }
}
