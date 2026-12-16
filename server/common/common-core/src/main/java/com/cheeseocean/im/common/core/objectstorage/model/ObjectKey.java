package com.cheeseocean.im.common.core.objectstorage.model;

import com.cheeseocean.im.common.core.objectstorage.ObjectStorageErrorCode;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageException;

/**
 * 对象存储内部唯一物理定位键（Bucket + 相对 Key），构造期拦截空白、前导斜杠与路径穿越片段。
 *
 * @author xxxcrel
 */
public record ObjectKey(String bucket, String key) {

    public ObjectKey {
        if (bucket == null || bucket.isBlank()) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "bucket must not be blank");
        }
        if (key == null || key.isBlank()) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "key must not be blank");
        }
        String normalizedBucket = bucket.trim();
        String normalizedKey = key.trim();
        if (normalizedBucket.contains("/") || normalizedBucket.contains("\\") || normalizedBucket.contains("..")) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "Invalid bucket name: " + normalizedBucket);
        }
        if (normalizedKey.startsWith("/") || normalizedKey.startsWith("\\")
                || normalizedKey.contains("\\") || containsParentSegment(normalizedKey)) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "Invalid object key: " + normalizedKey);
        }
        bucket = normalizedBucket;
        key = normalizedKey;
    }

    private static boolean containsParentSegment(String value) {
        String[] segments = value.split("/");
        for (String segment : segments) {
            if ("..".equals(segment) || ".".equals(segment) || segment.isEmpty()) {
                return true;
            }
        }
        return false;
    }
}
