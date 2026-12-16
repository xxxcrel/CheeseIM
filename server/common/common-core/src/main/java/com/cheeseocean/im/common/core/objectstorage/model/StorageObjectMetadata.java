package com.cheeseocean.im.common.core.objectstorage.model;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 对象存储物理元数据快照。
 *
 * @author xxxcrel
 */
public record StorageObjectMetadata(
        ObjectKey objectKey,
        long contentLength,
        String contentType,
        String etag,
        String checksum,
        Instant lastModified,
        Map<String, String> userMetadata
) {

    public StorageObjectMetadata {
        userMetadata = userMetadata == null
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(userMetadata));
    }
}
