package com.cheeseocean.im.media.config;

import com.cheeseocean.im.common.api.media.MediaType;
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

    private Storage storage = new Storage();
    private Upload upload = new Upload();
    private Download download = new Download();
    private Cleanup cleanup = new Cleanup();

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
        private String avatarBucket = "cheeseim-avatar";
        private String avatarPublicBaseUrl;
        private long avatarPublicUrlTtlSeconds = 86_400L;
        private Map<MediaType, String> profileByType = new EnumMap<>(MediaType.class);
        private Map<MediaType, String> bucketByType = new EnumMap<>(MediaType.class);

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
        private long maxImageBytes = 20L * 1024L * 1024L;
        private long maxVoiceBytes = 20L * 1024L * 1024L;
        private long maxVideoBytes = 200L * 1024L * 1024L;
        private long maxFileBytes = 100L * 1024L * 1024L;
        private long maxAvatarBytes = 5L * 1024L * 1024L;
        private long multipartThresholdBytes = 10L * 1024L * 1024L;
        private long partSizeBytes = 8L * 1024L * 1024L;
        private int maxPartsPerGrantRequest = 20;
        private long sessionExpirationSeconds = 3600L;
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
        private long urlExpirationSeconds = 600L;
        private int maxBatchSize = 50;
        private boolean blockRevokedAttachments = true;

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
        private long unreferencedGraceSeconds = 86_400L;
        private int batchSize = 100;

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
}
