package com.cheeseocean.im.common.core.objectstorage.model;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 短期下载授权结果，包含下载链接、可选请求头与过期时间。
 *
 * @author xxxcrel
 */
public record DownloadGrant(
        String downloadUrl,
        Map<String, String> headers,
        Instant expiresAt
) {

    public DownloadGrant {
        headers = headers == null
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(headers));
    }
}
