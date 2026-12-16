package com.cheeseocean.im.common.core.objectstorage.model;

import com.cheeseocean.im.common.core.objectstorage.ObjectStorageErrorCode;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageException;

import java.time.Duration;

/**
 * 创建短期下载授权的请求模型。
 *
 * @author xxxcrel
 */
public record DownloadRequest(
        ObjectKey objectKey,
        Duration expiresIn,
        String responseContentType,
        String responseContentDisposition
) {

    public DownloadRequest {
        if (objectKey == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "objectKey must not be null");
        }
        if (expiresIn == null || expiresIn.isZero() || expiresIn.isNegative()) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "expiresIn must be positive");
        }
        responseContentType = (responseContentType == null || responseContentType.isBlank())
                ? null
                : responseContentType.trim();
        responseContentDisposition = (responseContentDisposition == null || responseContentDisposition.isBlank())
                ? null
                : responseContentDisposition.trim();
    }
}
