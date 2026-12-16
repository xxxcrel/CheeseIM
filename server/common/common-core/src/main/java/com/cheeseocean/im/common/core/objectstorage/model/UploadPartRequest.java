package com.cheeseocean.im.common.core.objectstorage.model;

import com.cheeseocean.im.common.core.objectstorage.ObjectStorageErrorCode;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageException;

import java.time.Duration;

/**
 * 申请单个分片上传授权的请求模型。
 *
 * @author xxxcrel
 */
public record UploadPartRequest(
        ObjectKey objectKey,
        String providerUploadId,
        int partNumber,
        long partSizeBytes,
        Duration expiresIn
) {

    public UploadPartRequest {
        if (objectKey == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "objectKey must not be null");
        }
        if (providerUploadId == null || providerUploadId.isBlank()) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "providerUploadId must not be blank");
        }
        if (partNumber <= 0) {
            throw new ObjectStorageException(ObjectStorageErrorCode.PART_INVALID, "partNumber must be positive: " + partNumber);
        }
        if (partSizeBytes < 0L) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "partSizeBytes must not be negative");
        }
        if (expiresIn == null || expiresIn.isZero() || expiresIn.isNegative()) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "expiresIn must be positive");
        }
        providerUploadId = providerUploadId.trim();
    }
}
