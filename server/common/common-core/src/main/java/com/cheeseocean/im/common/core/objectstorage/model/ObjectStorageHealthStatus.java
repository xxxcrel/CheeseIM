package com.cheeseocean.im.common.core.objectstorage.model;

import java.time.Instant;

/**
 * 单个对象存储 Profile 的健康探针快照。
 *
 * @author xxxcrel
 */
public record ObjectStorageHealthStatus(
        boolean healthy,
        String profile,
        String providerId,
        String detail,
        Instant checkedAt
) {
}
