package com.cheeseocean.im.media.config;

import com.cheeseocean.im.common.api.media.MediaType;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 媒体服务业务策略配置，绑定 {@code cheeseim.media.*}。
 *
 * @author xxxcrel
 */
@ConfigurationProperties(prefix = "cheeseim.media")
public class MediaProperties {

    private Upload upload = new Upload();
    private Download download = new Download();
    private Cleanup cleanup = new Cleanup();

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
