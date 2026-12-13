package com.cheeseocean.im.common.core.store.lock;

import java.util.Optional;

/**
 * 轻量分布式租约锁端口，用于定时清理、后台协调等低频任务避免多副本并发争抢同一数据库资源。
 *
 * <p>租约持有者通过唯一 token 标识，释放时必须做 compare-and-delete 校验，防止慢节点误删已过期重入的新锁。</p>
 *
 * @author xxxcrel
 */
public interface DistributedLeaseLock {

    /**
     * 非阻塞尝试获取租约锁；获取成功返回持有者 token，否则返回空。
     */
    Optional<String> tryAcquire(String lockKey, long leaseMillis);

    /**
     * 释放租约锁；仅当锁仍归 {@code ownerToken} 持有时才删除。
     */
    void release(String lockKey, String ownerToken);
}
