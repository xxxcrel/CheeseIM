package com.cheeseocean.im.common.core.store.idempotency;

import java.time.Duration;

/**
 * 跨副本幂等占位存储抽象。
 *
 * @author xxxcrel
 */
public interface IdempotencyStore {

    /**
     * 原子写入幂等占位键；仅首次写入返回 true。
     */
    boolean putIfAbsent(String key, Duration ttl);

    /**
     * 释放幂等占位键，用于服务端异常或 5xx 失败时允许客户端重试。
     */
    void release(String key);
}
