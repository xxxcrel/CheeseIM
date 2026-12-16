package com.cheeseocean.im.common.core.objectstorage.model;

import com.cheeseocean.im.common.core.objectstorage.ObjectStorageErrorCode;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageException;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 服务端对象复制请求模型。
 *
 * @author xxxcrel
 */
public record CopyObjectRequest(
        ObjectKey sourceKey,
        ObjectKey targetKey,
        String contentType,
        Map<String, String> metadata
) {

    public CopyObjectRequest {
        if (sourceKey == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "sourceKey must not be null");
        }
        if (targetKey == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "targetKey must not be null");
        }
        contentType = (contentType == null || contentType.isBlank()) ? null : contentType.trim();
        metadata = metadata == null
                ? null
                : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }
}
