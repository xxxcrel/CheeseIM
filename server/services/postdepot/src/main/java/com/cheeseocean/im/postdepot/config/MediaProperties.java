package com.cheeseocean.im.postdepot.config;

import com.cheeseocean.im.common.api.enums.RuntimeConfigGroupEnum;
import com.cheeseocean.im.common.api.media.MediaType;
import com.cheeseocean.im.common.core.ops.RuntimeTunable;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.EnumMap;
import java.util.Map;

/**
 * 媒体服务业务策略配置，绑定 {@code cheeseim.media.*}。
 *
 * @author xxxcrel
 */
@ConfigurationProperties(prefix = "cheeseim.media")
public class MediaProperties {

    /** 存储路由与头像公开访问配置。 */
    private Storage storage = new Storage();
    /** 媒体上传限制、分片与预签名会话配置。 */
    private Upload upload = new Upload();
    /** 媒体下载授权与撤回拦截配置。 */
    private Download download = new Download();
    /** 孤儿媒体对象周期清理配置。 */
    private Cleanup cleanup = new Cleanup();
    /** 异步缩略图加工 Worker 配置。 */
    private Worker worker = new Worker();
    /** 数据库与对象存储一致性对账配置。 */
    private Reconcile reconcile = new Reconcile();

    public Storage getStorage() {
        return storage;
    }

    public void setStorage(Storage storage) {
        this.storage = storage == null ? new Storage() : storage;
    }

    public Upload getUpload() {
        return upload;
    }

    public void setUpload(Upload upload) {
        this.upload = upload == null ? new Upload() : upload;
    }

    public Download getDownload() {
        return download;
    }

    public void setDownload(Download download) {
        this.download = download == null ? new Download() : download;
    }

    public Cleanup getCleanup() {
        return cleanup;
    }

    public void setCleanup(Cleanup cleanup) {
        this.cleanup = cleanup == null ? new Cleanup() : cleanup;
    }

    public Worker getWorker() {
        return worker;
    }

    public void setWorker(Worker worker) {
        this.worker = worker == null ? new Worker() : worker;
    }

    public Reconcile getReconcile() {
        return reconcile;
    }

    public void setReconcile(Reconcile reconcile) {
        this.reconcile = reconcile == null ? new Reconcile() : reconcile;
    }

    public long maxBytesFor(MediaType mediaType) {
        if (mediaType == null) {
            return upload.getMaxFileBytes();
        }
        return switch (mediaType) {
            case IMAGE -> upload.getMaxImageBytes();
            case VOICE -> upload.getMaxVoiceBytes();
            case VIDEO -> upload.getMaxVideoBytes();
            case FILE -> upload.getMaxFileBytes();
            case AVATAR -> upload.getMaxAvatarBytes();
        };
    }

    /**
     * 按媒体类型隔离 Bucket 与逻辑存储 Profile 的路由配置；
     * 默认为头像分配独立 Bucket（{@code cheeseim-avatar}），可进一步指定独立 Profile 与公共只读 CDN 域名。
     */
    public static class Storage {
        /** 启动时是否自动检查并创建已配置的 Bucket（开发/自建 MinIO 可开启，生产公有云建议关闭并由运维预建）。 */
        private boolean autoCreateBuckets = false;
        /** 头像专用对象存储 Bucket 名称。 */
        private String avatarBucket = "cheeseim-avatar";
        /** 头像公共只读访问基地址（如 CDN 域名）；为空时回退签名 URL。 */
        private String avatarPublicBaseUrl;
        /** 未配置公共域名时生成的头像访问 URL 有效期（秒）。 */
        private long avatarPublicUrlTtlSeconds = 86_400L;
        /** 按媒体类型覆盖的逻辑存储 Profile 映射。 */
        private Map<MediaType, String> profileByType = new EnumMap<>(MediaType.class);
        /** 按媒体类型覆盖的对象存储 Bucket 映射。 */
        private Map<MediaType, String> bucketByType = new EnumMap<>(MediaType.class);

        public boolean isAutoCreateBuckets() {
            return autoCreateBuckets;
        }

        public void setAutoCreateBuckets(boolean autoCreateBuckets) {
            this.autoCreateBuckets = autoCreateBuckets;
        }

        public String getAvatarBucket() {
            return avatarBucket;
        }

        public void setAvatarBucket(String avatarBucket) {
            this.avatarBucket = avatarBucket;
        }

        public String getAvatarPublicBaseUrl() {
            return avatarPublicBaseUrl;
        }

        public void setAvatarPublicBaseUrl(String avatarPublicBaseUrl) {
            this.avatarPublicBaseUrl = avatarPublicBaseUrl;
        }

        public long getAvatarPublicUrlTtlSeconds() {
            return avatarPublicUrlTtlSeconds;
        }

        public void setAvatarPublicUrlTtlSeconds(long avatarPublicUrlTtlSeconds) {
            this.avatarPublicUrlTtlSeconds = avatarPublicUrlTtlSeconds;
        }

        public Map<MediaType, String> getProfileByType() {
            return profileByType;
        }

        public void setProfileByType(Map<MediaType, String> profileByType) {
            this.profileByType = new EnumMap<>(MediaType.class);
            if (profileByType != null) {
                this.profileByType.putAll(profileByType);
            }
        }

        public Map<MediaType, String> getBucketByType() {
            return bucketByType;
        }

        public void setBucketByType(Map<MediaType, String> bucketByType) {
            this.bucketByType = new EnumMap<>(MediaType.class);
            if (bucketByType != null) {
                this.bucketByType.putAll(bucketByType);
            }
        }
    }

    public static class Upload {
        /** 图片上传允许的最大字节数。 */
        @RuntimeTunable(
                group = RuntimeConfigGroupEnum.MEDIA_AND_STORAGE,
                description = "图片上传最大字节上限",
                min = 1024L * 1024L,
                max = 500L * 1024L * 1024L)
        private volatile long maxImageBytes = 50L * 1024L * 1024L;

        /** 语音上传允许的最大字节数。 */
        @RuntimeTunable(
                group = RuntimeConfigGroupEnum.MEDIA_AND_STORAGE,
                description = "语音上传最大字节上限",
                min = 1024L * 1024L,
                max = 500L * 1024L * 1024L)
        private volatile long maxVoiceBytes = 50L * 1024L * 1024L;

        /** 视频上传允许的最大字节数。 */
        @RuntimeTunable(
                group = RuntimeConfigGroupEnum.MEDIA_AND_STORAGE,
                description = "视频上传最大字节上限",
                min = 10L * 1024L * 1024L,
                max = 10L * 1024L * 1024L * 1024L)
        private volatile long maxVideoBytes = 1024L * 1024L * 1024L;

        /** 普通文件上传允许的最大字节数。 */
        @RuntimeTunable(
                group = RuntimeConfigGroupEnum.MEDIA_AND_STORAGE,
                description = "普通文件上传最大字节上限",
                min = 10L * 1024L * 1024L,
                max = 20L * 1024L * 1024L * 1024L)
        private volatile long maxFileBytes = 10L * 1024L * 1024L * 1024L;

        /** 头像上传允许的最大字节数。 */
        @RuntimeTunable(
                group = RuntimeConfigGroupEnum.MEDIA_AND_STORAGE,
                description = "头像上传最大字节上限",
                min = 256L * 1024L,
                max = 50L * 1024L * 1024L)
        private volatile long maxAvatarBytes = 10L * 1024L * 1024L;
        /** 触发分片上传的文件大小阈值（字节）。 */
        private long multipartThresholdBytes = 10L * 1024L * 1024L;
        /** 分片上传单片大小（字节）。 */
        private long partSizeBytes = 8L * 1024L * 1024L;
        /** 单次授权请求允许签发的最大分片 URL 数。 */
        private int maxPartsPerGrantRequest = 20;
        /** 上传会话有效期（秒）。 */
        private long sessionExpirationSeconds = 7200L;
        /** 单次预签名上传 URL 有效期（秒）。 */
        private long uploadUrlExpirationSeconds = 600L;

        public long getMaxImageBytes() {
            return maxImageBytes;
        }

        public void setMaxImageBytes(long maxImageBytes) {
            this.maxImageBytes = maxImageBytes;
        }

        public long getMaxVoiceBytes() {
            return maxVoiceBytes;
        }

        public void setMaxVoiceBytes(long maxVoiceBytes) {
            this.maxVoiceBytes = maxVoiceBytes;
        }

        public long getMaxVideoBytes() {
            return maxVideoBytes;
        }

        public void setMaxVideoBytes(long maxVideoBytes) {
            this.maxVideoBytes = maxVideoBytes;
        }

        public long getMaxFileBytes() {
            return maxFileBytes;
        }

        public void setMaxFileBytes(long maxFileBytes) {
            this.maxFileBytes = maxFileBytes;
        }

        public long getMaxAvatarBytes() {
            return maxAvatarBytes;
        }

        public void setMaxAvatarBytes(long maxAvatarBytes) {
            this.maxAvatarBytes = maxAvatarBytes;
        }

        public long getMultipartThresholdBytes() {
            return multipartThresholdBytes;
        }

        public void setMultipartThresholdBytes(long multipartThresholdBytes) {
            this.multipartThresholdBytes = multipartThresholdBytes;
        }

        public long getPartSizeBytes() {
            return partSizeBytes;
        }

        public void setPartSizeBytes(long partSizeBytes) {
            this.partSizeBytes = partSizeBytes;
        }

        public int getMaxPartsPerGrantRequest() {
            return maxPartsPerGrantRequest;
        }

        public void setMaxPartsPerGrantRequest(int maxPartsPerGrantRequest) {
            this.maxPartsPerGrantRequest = maxPartsPerGrantRequest;
        }

        public long getSessionExpirationSeconds() {
            return sessionExpirationSeconds;
        }

        public void setSessionExpirationSeconds(long sessionExpirationSeconds) {
            this.sessionExpirationSeconds = sessionExpirationSeconds;
        }

        public long getUploadUrlExpirationSeconds() {
            return uploadUrlExpirationSeconds;
        }

        public void setUploadUrlExpirationSeconds(long uploadUrlExpirationSeconds) {
            this.uploadUrlExpirationSeconds = uploadUrlExpirationSeconds;
        }
    }

    public static class Download {
        /** 预签名下载授权 URL 有效期（秒）。 */
        @RuntimeTunable(
                group = RuntimeConfigGroupEnum.MEDIA_AND_STORAGE,
                description = "预签名下载授权 URL 有效期（秒）",
                min = 60,
                max = 86_400)
        private volatile long urlExpirationSeconds = 600L;
        /** 单次批量签发下载 URL 允许的最大附件数。 */
        private int maxBatchSize = 50;

        /** 消息撤回后是否立即拒绝签发关联附件下载链接。 */
        @RuntimeTunable(
                group = RuntimeConfigGroupEnum.MEDIA_AND_STORAGE,
                description = "消息撤回后是否立即拒绝签发关联附件下载链接",
                confirmRequired = true)
        private volatile boolean blockRevokedAttachments = true;

        public long getUrlExpirationSeconds() {
            return urlExpirationSeconds;
        }

        public void setUrlExpirationSeconds(long urlExpirationSeconds) {
            this.urlExpirationSeconds = urlExpirationSeconds;
        }

        public int getMaxBatchSize() {
            return maxBatchSize;
        }

        public void setMaxBatchSize(int maxBatchSize) {
            this.maxBatchSize = maxBatchSize;
        }

        public boolean isBlockRevokedAttachments() {
            return blockRevokedAttachments;
        }

        public void setBlockRevokedAttachments(boolean blockRevokedAttachments) {
            this.blockRevokedAttachments = blockRevokedAttachments;
        }
    }

    public static class Cleanup {
        /** 孤儿媒体对象清理任务开关。 */
        @RuntimeTunable(
                group = RuntimeConfigGroupEnum.MEDIA_AND_STORAGE,
                description = "孤儿媒体对象清理任务开关")
        private volatile boolean enabled = true;
        /** 清理任务执行间隔（毫秒）。 */
        private long intervalMs = 60_000L;
        /** 未被引用的媒体对象宽限保留时长（秒），超时后才允许清理。 */
        private long unreferencedGraceSeconds = 86_400L;
        /** 单轮清理最大处理对象数。 */
        private int batchSize = 100;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public long getIntervalMs() {
            return intervalMs;
        }

        public void setIntervalMs(long intervalMs) {
            this.intervalMs = intervalMs;
        }

        public long getUnreferencedGraceSeconds() {
            return unreferencedGraceSeconds;
        }

        public void setUnreferencedGraceSeconds(long unreferencedGraceSeconds) {
            this.unreferencedGraceSeconds = unreferencedGraceSeconds;
        }

        public int getBatchSize() {
            return batchSize;
        }

        public void setBatchSize(int batchSize) {
            this.batchSize = batchSize;
        }
    }

    /**
     * 异步媒体处理 Worker 配置（缩略图生成、指数退避重试与租约时长）。
     */
    public static class Worker {
        /** 异步缩略图加工 Worker 开关。 */
        @RuntimeTunable(
                group = RuntimeConfigGroupEnum.MEDIA_AND_STORAGE,
                description = "异步缩略图加工 Worker 开关")
        private volatile boolean enabled = true;
        /** 任务轮询间隔（毫秒）。 */
        private long pollIntervalMs = 5_000L;
        /** 单轮拉取处理的任务批量大小。 */
        private int batchSize = 20;
        /** 单次任务认领租约时长（毫秒）。 */
        private long leaseMillis = 60_000L;
        /** 任务失败最大重试次数。 */
        private int maxRetries = 5;
        /** 失败重试初始退避时长（毫秒）。 */
        private long baseRetryBackoffMs = 5_000L;
        /** 失败重试最大退避时长（毫秒）。 */
        private long maxRetryBackoffMs = 300_000L;
        /** 生成缩略图的长边最大像素尺寸。 */
        private int thumbnailMaxDimension = 320;
        /** 允许生成缩略图的输入图片最大字节数。 */
        private int maxThumbnailInputBytes = 20 * 1024 * 1024;
        /** 允许生成缩略图的输入图片最大总像素数，防止像素炸弹 OOM。 */
        private long maxThumbnailInputPixels = 40_000_000L;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public long getPollIntervalMs() {
            return pollIntervalMs;
        }

        public void setPollIntervalMs(long pollIntervalMs) {
            this.pollIntervalMs = pollIntervalMs;
        }

        public int getBatchSize() {
            return batchSize;
        }

        public void setBatchSize(int batchSize) {
            this.batchSize = batchSize;
        }

        public long getLeaseMillis() {
            return leaseMillis;
        }

        public void setLeaseMillis(long leaseMillis) {
            this.leaseMillis = leaseMillis;
        }

        public int getMaxRetries() {
            return maxRetries;
        }

        public void setMaxRetries(int maxRetries) {
            this.maxRetries = maxRetries;
        }

        public long getBaseRetryBackoffMs() {
            return baseRetryBackoffMs;
        }

        public void setBaseRetryBackoffMs(long baseRetryBackoffMs) {
            this.baseRetryBackoffMs = baseRetryBackoffMs;
        }

        public long getMaxRetryBackoffMs() {
            return maxRetryBackoffMs;
        }

        public void setMaxRetryBackoffMs(long maxRetryBackoffMs) {
            this.maxRetryBackoffMs = maxRetryBackoffMs;
        }

        public int getThumbnailMaxDimension() {
            return thumbnailMaxDimension;
        }

        public void setThumbnailMaxDimension(int thumbnailMaxDimension) {
            this.thumbnailMaxDimension = thumbnailMaxDimension;
        }

        public int getMaxThumbnailInputBytes() {
            return maxThumbnailInputBytes;
        }

        public void setMaxThumbnailInputBytes(int maxThumbnailInputBytes) {
            this.maxThumbnailInputBytes = maxThumbnailInputBytes;
        }

        public long getMaxThumbnailInputPixels() {
            return maxThumbnailInputPixels;
        }

        public void setMaxThumbnailInputPixels(long maxThumbnailInputPixels) {
            this.maxThumbnailInputPixels = maxThumbnailInputPixels;
        }
    }

    /**
     * 数据库与对象存储一致性对账配置。
     */
    public static class Reconcile {
        /** 数据库与对象存储一致性周期对账任务开关。 */
        @RuntimeTunable(
                group = RuntimeConfigGroupEnum.MEDIA_AND_STORAGE,
                description = "数据库与对象存储一致性周期对账任务开关")
        private volatile boolean enabled = true;
        /** 对账任务执行间隔（毫秒）。 */
        private long intervalMs = 300_000L;
        /** 单轮对账最大扫描记录数。 */
        private int batchSize = 100;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public long getIntervalMs() {
            return intervalMs;
        }

        public void setIntervalMs(long intervalMs) {
            this.intervalMs = intervalMs;
        }

        public int getBatchSize() {
            return batchSize;
        }

        public void setBatchSize(int batchSize) {
            this.batchSize = batchSize;
        }
    }
}
