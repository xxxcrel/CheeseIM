package com.cheeseocean.im.common.core.objectstorage.model;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 单个分片的上传授权结果。
 *
 * @author xxxcrel
 */
public record UploadPartPlan(
        int partNumber,
        String uploadUrl,
        String httpMethod,
        Map<String, String> headers,
        Instant expiresAt
) {

    public UploadPartPlan {
        headers = headers == null
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(headers));
    }
}
