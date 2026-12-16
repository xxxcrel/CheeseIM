package com.cheeseocean.im.objectstorage.local;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 本地开发传输令牌解析后的声明，供本地流式端点与 TCK 校验操作权限与过期时间。
 *
 * @author xxxcrel
 */
public record LocalTransferClaims(
        int operationCode,
        String bucket,
        String key,
        String providerUploadId,
        Integer partNumber,
        String contentType,
        String contentDisposition,
        Map<String, String> userMetadata,
        long expiresAtMs
) {

    public LocalTransferClaims {
        userMetadata = userMetadata == null
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(userMetadata));
    }

    public LocalTransferOperation operation() {
        return LocalTransferOperation.fromCode(operationCode);
    }
}
