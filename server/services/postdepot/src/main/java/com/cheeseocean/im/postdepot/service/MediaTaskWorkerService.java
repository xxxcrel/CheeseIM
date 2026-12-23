package com.cheeseocean.im.postdepot.service;

import com.cheeseocean.im.common.api.media.MediaObjectStatus;
import com.cheeseocean.im.common.api.media.MediaTaskStatus;
import com.cheeseocean.im.common.api.media.MediaTaskType;
import com.cheeseocean.im.common.api.media.MediaType;
import com.cheeseocean.im.common.api.media.MediaVariantStatus;
import com.cheeseocean.im.common.api.media.MediaVariantType;
import com.cheeseocean.im.common.core.business.model.MediaObject;
import com.cheeseocean.im.common.core.business.model.MediaTask;
import com.cheeseocean.im.common.core.business.model.MediaVariant;
import com.cheeseocean.im.common.core.business.repository.MediaRepository;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageException;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProvider;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProviderRegistry;
import com.cheeseocean.im.common.core.objectstorage.model.ObjectKey;
import com.cheeseocean.im.postdepot.config.MediaProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 异步媒体处理 Worker 服务：负责幂等入队、租约认领、缩略图衍生版本生成、指数退避重试与死信收敛。
 *
 * <p>媒体处理完全与实时消息收发路径解耦；任一任务失败仅影响衍生版本可用性，绝不阻断原图访问与消息投递。</p>
 *
 * @author xxxcrel
 */
public class MediaTaskWorkerService {

    private final MediaRepository mediaRepository;
    private final ObjectStorageProviderRegistry providerRegistry;
    private final MediaProperties mediaProperties;
    private final ImageThumbnailGenerator thumbnailGenerator;
    private final MeterRegistry meterRegistry;
    private final String workerId;

    public MediaTaskWorkerService(
            MediaRepository mediaRepository,
            ObjectStorageProviderRegistry providerRegistry,
            MediaProperties mediaProperties,
            ImageThumbnailGenerator thumbnailGenerator,
            MeterRegistry meterRegistry) {
        this(
                mediaRepository,
                providerRegistry,
                mediaProperties,
                thumbnailGenerator,
                meterRegistry,
                "media-worker-" + UUID.randomUUID().toString().substring(0, 8));
    }

    public MediaTaskWorkerService(
            MediaRepository mediaRepository,
            ObjectStorageProviderRegistry providerRegistry,
            MediaProperties mediaProperties,
            ImageThumbnailGenerator thumbnailGenerator,
            MeterRegistry meterRegistry,
            String workerId) {
        this.mediaRepository = Objects.requireNonNull(mediaRepository, "mediaRepository");
        this.providerRegistry = Objects.requireNonNull(providerRegistry, "providerRegistry");
        this.mediaProperties = Objects.requireNonNull(mediaProperties, "mediaProperties");
        this.thumbnailGenerator = Objects.requireNonNull(thumbnailGenerator, "thumbnailGenerator");
        this.meterRegistry = meterRegistry;
        this.workerId = (workerId == null || workerId.isBlank()) ? "media-worker" : workerId.trim();
    }

    /**
     * 为图片/头像媒体幂等入队缩略图生成任务；入队失败仅记告警，绝不影响主上传完成链路。
     */
    public boolean enqueueThumbnailTaskIfEligible(MediaObject mediaObject) {
        if (mediaObject == null || mediaObject.getStatus() != MediaObjectStatus.AVAILABLE) {
            return false;
        }
        if (mediaObject.getMediaType() != MediaType.IMAGE && mediaObject.getMediaType() != MediaType.AVATAR) {
            return false;
        }
        if (!mediaProperties.getWorker().isEnabled()) {
            return false;
        }
        long nowMs = System.currentTimeMillis();
        MediaTask task = new MediaTask();
        task.setTaskId("mtk_" + UUID.randomUUID().toString().replace("-", ""));
        task.setMediaId(mediaObject.getMediaId());
        task.setTenantId(mediaObject.getTenantId());
        task.setTaskType(MediaTaskType.IMAGE_THUMBNAIL);
        task.setStatus(MediaTaskStatus.PENDING);
        task.setRetryCount(0);
        task.setMaxRetries(Math.max(1, mediaProperties.getWorker().getMaxRetries()));
        task.setNextRetryAt(nowMs);
        task.setLeaseExpiresAt(0L);
        task.setCreatedAt(nowMs);
        task.setUpdatedAt(nowMs);
        try {
            return mediaRepository.saveTaskIfAbsent(task);
        } catch (RuntimeException ex) {
            CommonLoggers.POSTDEPOT.warn("Failed to enqueue thumbnail task for mediaId={}", mediaObject.getMediaId(), ex);
            return false;
        }
    }

    /**
     * 认领并处理一批到期异步媒体任务，返回本轮处理的任务数量。
     */
    public int processDueTasks(long nowMillis) {
        int batchSize = Math.max(1, mediaProperties.getWorker().getBatchSize());
        long leaseExpiresAt = nowMillis + Math.max(5_000L, mediaProperties.getWorker().getLeaseMillis());
        List<MediaTask> tasks = mediaRepository.claimDueTasks(nowMillis, workerId, leaseExpiresAt, batchSize);
        int processed = 0;
        for (MediaTask task : tasks) {
            executeTask(task, nowMillis);
            processed++;
        }
        return processed;
    }

    private void executeTask(MediaTask task, long nowMillis) {
        long startNanos = System.nanoTime();
        String resultTag = "succeeded";
        try {
            if (task.getTaskType() == MediaTaskType.IMAGE_THUMBNAIL) {
                executeImageThumbnailTask(task, nowMillis);
            } else {
                markSucceeded(task, nowMillis);
            }
        } catch (RuntimeException ex) {
            resultTag = handleTaskFailure(task, ex, nowMillis);
        } finally {
            recordTaskMetric(task.getTaskType(), resultTag, System.nanoTime() - startNanos);
        }
    }

    private void executeImageThumbnailTask(MediaTask task, long nowMillis) {
        Optional<MediaVariant> existing = mediaRepository.findVariant(task.getMediaId(), MediaVariantType.THUMBNAIL);
        if (existing.isPresent() && existing.get().getStatus() == MediaVariantStatus.AVAILABLE) {
            markSucceeded(task, nowMillis);
            return;
        }
        MediaObject mediaObject = mediaRepository.findObjectById(task.getMediaId()).orElse(null);
        if (mediaObject == null || mediaObject.getStatus() != MediaObjectStatus.AVAILABLE) {
            // 媒体已删除/不可用时不再重试，直接收敛成功。
            markSucceeded(task, nowMillis);
            return;
        }

        ObjectStorageProvider provider = providerRegistry.getProvider(mediaObject.getStorageProfile());
        byte[] sourceBytes = provider.readBytes(
                new ObjectKey(mediaObject.getBucket(), mediaObject.getObjectKey()),
                Math.max(1024, mediaProperties.getWorker().getMaxThumbnailInputBytes()));

        ImageThumbnailGenerator.ThumbnailResult thumb = thumbnailGenerator.generate(
                sourceBytes,
                mediaProperties.getWorker().getThumbnailMaxDimension(),
                mediaProperties.getWorker().getMaxThumbnailInputPixels());

        String thumbKey = mediaObject.getObjectKey() + "_thumb." + thumb.fileExtension();
        provider.putObject(
                new ObjectKey(mediaObject.getBucket(), thumbKey),
                thumb.bytes(),
                thumb.mimeType(),
                Map.of(
                        "media-id", mediaObject.getMediaId(),
                        "variant", MediaVariantType.THUMBNAIL.getCode()));

        MediaVariant variant = existing.orElseGet(() -> {
            MediaVariant created = new MediaVariant();
            created.setVariantId("mv_" + UUID.randomUUID().toString().replace("-", ""));
            created.setMediaId(mediaObject.getMediaId());
            created.setTenantId(mediaObject.getTenantId());
            created.setVariantType(MediaVariantType.THUMBNAIL);
            created.setCreatedAt(nowMillis);
            return created;
        });
        variant.setStorageProfile(mediaObject.getStorageProfile());
        variant.setBucket(mediaObject.getBucket());
        variant.setObjectKey(thumbKey);
        variant.setMimeType(thumb.mimeType());
        variant.setFileSize(thumb.bytes().length);
        variant.setWidth(thumb.thumbWidth());
        variant.setHeight(thumb.thumbHeight());
        variant.setStatus(MediaVariantStatus.AVAILABLE);
        variant.setUpdatedAt(nowMillis);
        mediaRepository.saveVariant(variant);

        if (mediaObject.getWidth() == null || mediaObject.getHeight() == null) {
            mediaObject.setWidth(thumb.originalWidth());
            mediaObject.setHeight(thumb.originalHeight());
            mediaObject.setUpdatedAt(nowMillis);
            mediaRepository.updateObject(mediaObject);
        }

        markSucceeded(task, nowMillis);
    }

    private void markSucceeded(MediaTask task, long nowMillis) {
        task.setStatus(MediaTaskStatus.SUCCEEDED);
        task.setLeaseOwner(null);
        task.setLeaseExpiresAt(0L);
        task.setLastError(null);
        task.setUpdatedAt(nowMillis);
        mediaRepository.updateTask(task);
    }

    private String handleTaskFailure(MediaTask task, RuntimeException ex, long nowMillis) {
        int nextRetryCount = task.getRetryCount() + 1;
        int maxRetries = Math.max(1, task.getMaxRetries());
        String errorSummary = truncateError(ex);
        task.setRetryCount(nextRetryCount);
        task.setLeaseOwner(null);
        task.setLeaseExpiresAt(0L);
        task.setLastError(errorSummary);
        task.setUpdatedAt(nowMillis);

        if (nextRetryCount >= maxRetries) {
            task.setStatus(MediaTaskStatus.DEAD);
            task.setNextRetryAt(0L);
            mediaRepository.updateTask(task);
            CommonLoggers.POSTDEPOT.warn("event=media_task_dead taskId={} mediaId={} taskType={} error={}",
                    task.getTaskId(), task.getMediaId(), task.getTaskType(), errorSummary);
            return "dead";
        }
        long backoffMs = computeBackoffMs(nextRetryCount);
        task.setStatus(MediaTaskStatus.FAILED);
        task.setNextRetryAt(nowMillis + backoffMs);
        mediaRepository.updateTask(task);
        CommonLoggers.POSTDEPOT.warn("event=media_task_retry_scheduled taskId={} mediaId={} retry={}/{} nextRetryMs={}",
                task.getTaskId(), task.getMediaId(), nextRetryCount, maxRetries, backoffMs);
        return "retry";
    }

    private long computeBackoffMs(int retryCount) {
        long base = Math.max(100L, mediaProperties.getWorker().getBaseRetryBackoffMs());
        long max = Math.max(base, mediaProperties.getWorker().getMaxRetryBackoffMs());
        int shift = Math.min(20, Math.max(0, retryCount - 1));
        long multiplier = 1L << shift;
        if (base > max / multiplier) {
            return max;
        }
        return Math.min(max, base * multiplier);
    }

    private static String truncateError(Throwable ex) {
        if (ex instanceof ObjectStorageException storageException) {
            return ex.getClass().getSimpleName() + ": " + storageException.getErrorCode();
        }
        return SafeLogSanitizer.exceptionSummary(ex);
    }

    private void recordTaskMetric(MediaTaskType taskType, String result, long durationNanos) {
        if (meterRegistry == null || taskType == null) {
            return;
        }
        String typeTag = taskType.getCode();
        meterRegistry.counter("cheeseim_media_task_total",
                "task_type", typeTag,
                "result", result).increment();
        Timer.builder("cheeseim_media_task_duration")
                .tag("task_type", typeTag)
                .tag("result", result)
                .register(meterRegistry)
                .record(durationNanos, TimeUnit.NANOSECONDS);
    }
}
