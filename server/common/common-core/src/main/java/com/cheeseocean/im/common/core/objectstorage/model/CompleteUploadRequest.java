package com.cheeseocean.im.common.core.objectstorage.model;

import com.cheeseocean.im.common.core.objectstorage.ObjectStorageErrorCode;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageException;

import java.util.List;

/**
 * 合并分片上传的请求模型。
 *
 * @author xxxcrel
 */
public record CompleteUploadRequest(
        ObjectKey objectKey,
        String providerUploadId,
        List<CompletedPart> parts
) {

    public CompleteUploadRequest {
        if (objectKey == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "objectKey must not be null");
        }
        if (providerUploadId == null || providerUploadId.isBlank()) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "providerUploadId must not be blank");
        }
        if (parts == null || parts.isEmpty()) {
            throw new ObjectStorageException(ObjectStorageErrorCode.PART_INVALID, "parts must not be empty");
        }
        providerUploadId = providerUploadId.trim();
        parts = List.copyOf(parts);
    }
}
