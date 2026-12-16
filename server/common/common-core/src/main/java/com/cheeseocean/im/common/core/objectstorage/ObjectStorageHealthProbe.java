package com.cheeseocean.im.common.core.objectstorage;

import com.cheeseocean.im.common.core.objectstorage.model.ObjectStorageHealthStatus;

import java.util.Map;

/**
 * 对象存储健康探针端口，独立于进程 Liveness 与业务 DB Readiness。
 *
 * @author xxxcrel
 */
@FunctionalInterface
public interface ObjectStorageHealthProbe {

    /**
     * 检查全部已注册逻辑存储 Profile 的健康状态。
     */
    Map<String, ObjectStorageHealthStatus> checkAll();
}
