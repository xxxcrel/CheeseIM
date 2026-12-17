package com.cheeseocean.im.postdepot.service;

import com.cheeseocean.im.common.api.media.MediaObjectStatus;
import com.cheeseocean.im.common.api.media.MediaUploadSessionStatus;
import com.cheeseocean.im.common.api.media.MediaVariantStatus;
import com.cheeseocean.im.common.core.business.model.MediaObject;
import com.cheeseocean.im.common.core.business.model.MediaUploadSession;
import com.cheeseocean.im.common.core.business.model.MediaVariant;
import com.cheeseocean.im.common.core.business.repository.MediaRepository;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProvider;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProviderRegistry;
import com.cheeseocean.im.common.core.objectstorage.UploadMode;
import com.cheeseocean.im.common.core.objectstorage.model.AbortUploadRequest;
import com.cheeseocean.im.common.core.objectstorage.model.ObjectKey;
import com.cheeseocean.im.postdepot.config.MediaProperties;

import java.util.List;
import java.util.Objects;

/**
 * 媒体过期上传会话与失败/过期孤儿对象有界清理器，避免对象存储长期累积未完成分片与无效文件。
 *
 * @author xxxcrel
 */
public class MediaOrphanCleanupService {

    private final MediaRepository mediaRepository;
    private final ObjectStorageProviderRegistry providerRegistry;
    private final MediaProperties mediaProperties;

    public MediaOrphanCleanupService(
            MediaRepository mediaRepository,
            ObjectStorageProviderRegistry providerRegistry,
            MediaProperties mediaProperties) {
        this.mediaRepository = Objects.requireNonNull(mediaRepository, "mediaRepository");
        this.providerRegistry = Objects.requireNonNull(providerRegistry, "providerRegistry");
        this.mediaProperties = Objects.requireNonNull(mediaProperties, "mediaProperties");
    }

    /**
     * 清理一批已过期的 OPEN 上传会话：中止 Multipart 上传并将对应会话与媒体对象收敛为 EXPIRED。
     */
    public int expireOpenUploadSessions(long nowMillis) {
        int limit = Math.max(1, mediaProperties.getCleanup().getBatchSize());
        List<MediaUploadSession> expiredSessions = mediaRepository.findExpiredOpenSessions(nowMillis, limit);
        int processed = 0;
        for (MediaUploadSession session : expiredSessions) {
            try {
                MediaObject mediaObject = mediaRepository.findObjectById(session.getMediaId()).orElse(null);
                if (mediaObject != null
                        && session.getUploadMode() == UploadMode.MULTIPART
                        && session.getProviderUploadId() != null) {
                    ObjectStorageProvider provider = providerRegistry.getProvider(mediaObject.getStorageProfile());
                    provider.abortMultipartUpload(new AbortUploadRequest(
                            new ObjectKey(mediaObject.getBucket(), mediaObject.getObjectKey()),
                            session.getProviderUploadId()));
                }
                session.setStatus(MediaUploadSessionStatus.EXPIRED);
                session.setUpdatedAt(nowMillis);
                mediaRepository.updateUploadSession(session);
                if (mediaObject != null
                        && (mediaObject.getStatus() == MediaObjectStatus.INIT
                        || mediaObject.getStatus() == MediaObjectStatus.UPLOADING)) {
                    mediaObject.setStatus(MediaObjectStatus.EXPIRED);
                    mediaObject.setUpdatedAt(nowMsOrNow(nowMillis));
                    mediaRepository.updateObject(mediaObject);
                }
                processed++;
            } catch (RuntimeException ex) {
                CommonLoggers.POSTDEPOT.warn("Failed to expire upload session: uploadId={}", session.getUploadId(), ex);
            }
        }
        return processed;
    }

    /**
     * 清理超过宽限期的 FAILED / EXPIRED 媒体物理对象并置状态为 DELETED。
     */
    public int purgeExpiredOrFailedObjects(long nowMillis) {
        int limit = Math.max(1, mediaProperties.getCleanup().getBatchSize());
        long cutoffMs = nowMillis - Math.max(60L, mediaProperties.getCleanup().getUnreferencedGraceSeconds()) * 1000L;
        List<MediaObject> candidates = mediaRepository.findObjectsByStatusesUpdatedBefore(
                List.of(MediaObjectStatus.EXPIRED, MediaObjectStatus.FAILED),
                cutoffMs,
                limit);
        int purged = 0;
        for (MediaObject obj : candidates) {
            try {
                obj.setStatus(MediaObjectStatus.DELETING);
                obj.setUpdatedAt(nowMillis);
                mediaRepository.updateObject(obj);

                List<MediaVariant> variants = mediaRepository.findVariantsByMediaIds(List.of(obj.getMediaId()));
                for (MediaVariant variant : variants) {
                    if (variant.getStatus() == MediaVariantStatus.DELETED) {
                        continue;
                    }
                    ObjectStorageProvider variantProvider = providerRegistry.getProvider(variant.getStorageProfile());
                    variantProvider.deleteObject(new ObjectKey(variant.getBucket(), variant.getObjectKey()));
                    variant.setStatus(MediaVariantStatus.DELETED);
                    variant.setUpdatedAt(nowMillis);
                    mediaRepository.updateVariant(variant);
                }

                ObjectStorageProvider provider = providerRegistry.getProvider(obj.getStorageProfile());
                provider.deleteObject(new ObjectKey(obj.getBucket(), obj.getObjectKey()));

                obj.setStatus(MediaObjectStatus.DELETED);
                obj.setUpdatedAt(nowMillis);
                mediaRepository.updateObject(obj);
                purged++;
            } catch (RuntimeException ex) {
                CommonLoggers.POSTDEPOT.warn("Failed to purge orphan media object: mediaId={}", obj.getMediaId(), ex);
            }
        }
        return purged;
    }

    private static long nowMsOrNow(long nowMillis) {
        return nowMillis > 0L ? nowMillis : System.currentTimeMillis();
    }
}
