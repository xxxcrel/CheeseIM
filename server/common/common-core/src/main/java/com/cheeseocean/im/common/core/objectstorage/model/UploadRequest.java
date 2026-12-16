package com.cheeseocean.im.common.core.objectstorage.model;

import com.cheeseocean.im.common.core.objectstorage.ObjectStorageErrorCode;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageException;
import com.cheeseocean.im.common.core.objectstorage.UploadMode;

import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 创建上传计划的统一输入参数。
 *
 * @author xxxcrel
 */
public record UploadRequest(
        ObjectKey objectKey,
        String contentType,
        long expectedSizeBytes,
        String expectedChecksum,
        UploadMode uploadMode,
        Duration expiresIn,
        Map<String, String> metadata
) {

    public UploadRequest {
        if (objectKey == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "objectKey must not be null");
        }
        if (expectedSizeBytes < 0L) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "expectedSizeBytes must not be negative");
        }
        if (uploadMode == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "uploadMode must not be null");
        }
        if (expiresIn == null || expiresIn.isZero() || expiresIn.isNegative()) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "expiresIn must be positive");
        }
        contentType = (contentType == null || contentType.isBlank()) ? "application/octet-stream" : contentType.trim();
        metadata = metadata == null
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }
}
