package com.cheeseocean.im.postdepot.service;

import com.cheeseocean.im.common.api.media.MediaObjectStatus;
import com.cheeseocean.im.common.api.media.MediaType;
import com.cheeseocean.im.common.api.media.MediaVariantStatus;
import com.cheeseocean.im.common.api.message.AttachmentAccessInfo;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.core.business.model.MediaObject;
import com.cheeseocean.im.common.core.business.model.MediaVariant;
import com.cheeseocean.im.common.core.business.repository.MediaRepository;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageErrorCode;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageException;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProvider;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProviderRegistry;
import com.cheeseocean.im.common.core.objectstorage.model.ObjectKey;
import com.cheeseocean.im.postdepot.config.MediaProperties;
import io.micrometer.core.instrument.MeterRegistry;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 媒体元数据与对象存储一致性对账及未引用聊天附件清理服务。
 *
 * <p>职责包含两部分：
 * 1) 有界抽检 {@code AVAILABLE} 媒体对象在对象存储中的物理存在性与字节长度，输出漂移指标而不做盲目破坏性删除；
 * 2) 针对超过宽限期且未绑定任何消息引用的非头像聊天附件，经 {@link MessageHistoryQueryService} 二次确认后安全清理物理对象与衍生版本。</p>
 *
 * @author xxxcrel
 */
public class MediaReconciliationService {

    private final MediaRepository mediaRepository;
    private final ObjectStorageProviderRegistry providerRegistry;
    private final MessageHistoryQueryService historyQueryService;
    private final MediaProperties mediaProperties;
    private final MeterRegistry meterRegistry;

    public MediaReconciliationService(
            MediaRepository mediaRepository,
            ObjectStorageProviderRegistry providerRegistry,
            MessageHistoryQueryService historyQueryService,
            MediaProperties mediaProperties,
            MeterRegistry meterRegistry) {
        this.mediaRepository = Objects.requireNonNull(mediaRepository, "mediaRepository");
        this.providerRegistry = Objects.requireNonNull(providerRegistry, "providerRegistry");
        this.historyQueryService = historyQueryService;
        this.mediaProperties = Objects.requireNonNull(mediaProperties, "mediaProperties");
        this.meterRegistry = meterRegistry;
    }

    /**
     * 对一批 {@code AVAILABLE} 媒体对象执行数据库与对象存储一致性核对（支持灾备恢复后抽检与常态巡检）。
     */
    public ReconciliationSummary reconcileAvailableObjects(long nowMillis) {
        int batchSize = Math.max(1, mediaProperties.getReconcile().getBatchSize());
        List<MediaObject> candidates = mediaRepository.findObjectsByStatusesUpdatedBefore(
                List.of(MediaObjectStatus.AVAILABLE),
                nowMillis,
                batchSize);
        int scanned = 0;
        int missing = 0;
        int sizeMismatch = 0;
        int errors = 0;
        List<String> missingMediaIds = new ArrayList<>();

        for (MediaObject obj : candidates) {
            scanned++;
            try {
                ObjectStorageProvider provider = providerRegistry.getProvider(obj.getStorageProfile());
                var meta = provider.headObject(new ObjectKey(obj.getBucket(), obj.getObjectKey()));
                if (obj.getFileSize() > 0L && meta.contentLength() != obj.getFileSize()) {
                    sizeMismatch++;
                    recordDrift("size_mismatch");
                    CommonLoggers.POSTDEPOT.warn("Media size drift detected: mediaId={}, dbSize={}, storageSize={}",
                            obj.getMediaId(), obj.getFileSize(), meta.contentLength());
                }
            } catch (ObjectStorageException ex) {
                if (ex.getErrorCode() == ObjectStorageErrorCode.OBJECT_NOT_FOUND) {
                    missing++;
                    missingMediaIds.add(obj.getMediaId());
                    recordDrift("missing_object");
                    CommonLoggers.POSTDEPOT.warn("Media object missing in storage: mediaId={}, profile={}, bucket={}",
                            obj.getMediaId(), obj.getStorageProfile(), obj.getBucket());
                } else {
                    errors++;
                    recordDrift("storage_error");
                }
            } catch (RuntimeException ex) {
                errors++;
                recordDrift("storage_error");
            }
        }
        if (meterRegistry != null && scanned > 0) {
            meterRegistry.counter("cheeseim_media_reconcile_scanned_total").increment(scanned);
        }
        return new ReconciliationSummary(scanned, missing, sizeMismatch, errors, List.copyOf(missingMediaIds));
    }

    /**
     * 清理超过宽限期且未在消息历史中建立附件引用的孤儿聊天附件（严格跳过 {@link MediaType#AVATAR}）。
     * 当 {@link MessageHistoryQueryService} 不可用或调用异常时严格 Fail-Closed，不删除任何对象。
     */
    public int purgeUnreferencedChatAttachments(long nowMillis) {
        if (historyQueryService == null) {
            return 0;
        }
        int batchSize = Math.max(1, mediaProperties.getCleanup().getBatchSize());
        long cutoffMs = nowMillis - Math.max(60L, mediaProperties.getCleanup().getUnreferencedGraceSeconds()) * 1000L;
        List<MediaObject> candidates = mediaRepository.findObjectsByStatusesUpdatedBefore(
                List.of(MediaObjectStatus.AVAILABLE),
                cutoffMs,
                batchSize);
        List<MediaObject> chatCandidates = candidates.stream()
                .filter(obj -> obj.getMediaType() != null && obj.getMediaType().isChatAttachment())
                .toList();
        if (chatCandidates.isEmpty()) {
            return 0;
        }

        List<String> candidateIds = chatCandidates.stream().map(MediaObject::getMediaId).toList();
        Map<String, AttachmentAccessInfo> references;
        try {
            references = historyQueryService.findAttachmentAccessInfos(candidateIds);
        } catch (RuntimeException ex) {
            CommonLoggers.POSTDEPOT.warn("Skipping unreferenced attachment cleanup because postmaster query failed", ex);
            return 0;
        }
        if (references == null) {
            return 0;
        }

        int purged = 0;
        for (MediaObject obj : chatCandidates) {
            if (references.containsKey(obj.getMediaId())) {
                continue;
            }
            try {
                obj.setStatus(MediaObjectStatus.DELETING);
                obj.setUpdatedAt(nowMillis);
                mediaRepository.updateObject(obj);

                deleteVariants(obj.getMediaId(), nowMillis);
                ObjectStorageProvider provider = providerRegistry.getProvider(obj.getStorageProfile());
                provider.deleteObject(new ObjectKey(obj.getBucket(), obj.getObjectKey()));

                obj.setStatus(MediaObjectStatus.DELETED);
                obj.setUpdatedAt(nowMillis);
                mediaRepository.updateObject(obj);
                purged++;
                recordCleanup("unreferenced_purged");
            } catch (RuntimeException ex) {
                recordCleanup("unreferenced_failed");
                CommonLoggers.POSTDEPOT.warn("Failed to purge unreferenced chat mediaId={}", obj.getMediaId(), ex);
            }
        }
        return purged;
    }

    private void deleteVariants(String mediaId, long nowMillis) {
        List<MediaVariant> variants = mediaRepository.findVariantsByMediaIds(List.of(mediaId));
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
    }

    private void recordDrift(String reason) {
        if (meterRegistry == null) {
            return;
        }
        meterRegistry.counter("cheeseim_media_reconcile_drift_total", "reason", reason).increment();
    }

    private void recordCleanup(String result) {
        if (meterRegistry == null) {
            return;
        }
        meterRegistry.counter("cheeseim_media_orphan_cleanup_total", "result", result).increment();
    }

    /**
     * 单轮对账结果摘要。
     */
    public record ReconciliationSummary(
            int scanned,
            int missingObjects,
            int sizeMismatches,
            int errors,
            List<String> missingMediaIds
    ) {
    }
}
