package com.cheeseocean.im.common.core.business.repository;

import com.cheeseocean.im.common.api.media.MediaObjectStatus;
import com.cheeseocean.im.common.core.business.model.MediaObject;
import com.cheeseocean.im.common.core.business.model.MediaUploadSession;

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
}
