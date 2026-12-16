package com.cheeseocean.im.common.core.objectstorage.model;

import com.cheeseocean.im.common.core.objectstorage.ObjectStorageErrorCode;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageException;

/**
 * 已上传分片摘要（分片号与对应 ETag）。
 *
 * @author xxxcrel
 */
public record CompletedPart(int partNumber, String etag) {

    public CompletedPart {
        if (partNumber <= 0) {
            throw new ObjectStorageException(ObjectStorageErrorCode.PART_INVALID, "partNumber must be positive: " + partNumber);
        }
        if (etag == null || etag.isBlank()) {
            throw new ObjectStorageException(ObjectStorageErrorCode.PART_INVALID, "etag must not be blank");
        }
        etag = etag.trim();
    }
}
