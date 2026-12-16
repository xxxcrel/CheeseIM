package com.cheeseocean.im.common.core.objectstorage;

/**
 * 对象存储 Provider 能力声明，用于让媒体业务层按能力选择上传/校验策略。
 *
 * @author xxxcrel
 */
public record ObjectStorageCapabilities(
        boolean directUpload,
        boolean directDownload,
        boolean multipartUpload,
        boolean objectCopy,
        boolean checksumVerification,
        boolean presignedUrl,
        long minPartSizeBytes,
        int maxPartCount,
        long maxSingleObjectBytes
) {
}
