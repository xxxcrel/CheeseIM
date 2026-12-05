package com.cheeseocean.im.common.core.store.session;

import com.cheeseocean.im.common.api.session.UserSecurityState;

/**
 * 用户安全状态版本化专用存储端口。
 *
 * <p>以 {@code (tokenVersion, updatedAt)} 作为单调比较键，拒绝旧回源或乱序写者覆盖较新安全状态。</p>
 */
public interface UserSecurityStateStore {

    /**
     * 读取缓存中的用户安全状态；未命中返回 {@code null}。
     */
    UserSecurityState findByUserId(String userId);

    /**
     * 仅当传入状态严格更新（更高 {@code tokenVersion}，或同版本且更高 {@code updatedAt}）时写入，
     * 返回存储中最终生效的状态快照。
     */
    UserSecurityState putIfNewer(UserSecurityState state, long ttlMs);

    /**
     * 删除指定用户的安全状态缓存，仅用于写入异常后的兜底清理。
     */
    void evict(String userId);
}
