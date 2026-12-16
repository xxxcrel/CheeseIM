package com.cheeseocean.im.common.core.objectstorage.model;

import com.cheeseocean.im.common.core.objectstorage.ObjectStorageErrorCode;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageException;

/**
 * 终止分片上传会话的请求模型。
 *
 * @author xxxcrel
 */
public record AbortUploadRequest(ObjectKey objectKey, String providerUploadId) {

    public AbortUploadRequest {
        if (objectKey == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "objectKey must not be null");
        }
        if (providerUploadId == null || providerUploadId.isBlank()) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "providerUploadId must not be blank");
        }
        providerUploadId = providerUploadId.trim();
    }
}
