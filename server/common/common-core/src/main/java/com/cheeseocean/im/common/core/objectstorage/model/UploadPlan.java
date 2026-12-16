package com.cheeseocean.im.common.core.objectstorage.model;

import com.cheeseocean.im.common.core.objectstorage.UploadMode;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Provider 返回的统一上传计划：单次 PUT 携带直传 URL 与请求头，Multipart 携带内部 {@code providerUploadId}。
 *
 * @author xxxcrel
 */
public record UploadPlan(
        UploadMode uploadMode,
        String uploadUrl,
        String httpMethod,
        Map<String, String> headers,
        String providerUploadId,
        Instant expiresAt
) {

    public UploadPlan {
        headers = headers == null
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(headers));
    }
}
