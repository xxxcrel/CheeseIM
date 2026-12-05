package com.cheeseocean.im.common.core.store.session.rocksdb;

import com.cheeseocean.im.common.api.session.UserSecurityState;
import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.store.rocksdb.RocksDbSupport;
import com.cheeseocean.im.common.core.store.session.UserSecurityStateStore;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;

/**
 * {@link UserSecurityStateStore} 的 RocksDB 单机实现，保持与 Redis 相同的单调版本覆盖语义。
 */
public class RocksDbUserSecurityStateStore implements UserSecurityStateStore {

    private final RocksDbSupport support;

    public RocksDbUserSecurityStateStore(Path dataDirectory, ObjectMapper objectMapper) {
        this(new RocksDbSupport(dataDirectory, objectMapper));
    }

    public RocksDbUserSecurityStateStore(RocksDbSupport support) {
        this.support = Objects.requireNonNull(support, "support");
    }

    @Override
    public synchronized UserSecurityState findByUserId(String userId) {
        if (userId == null || userId.isBlank()) {
            return null;
        }
        return support.get(RedisKeys.userSecurity(userId), UserSecurityState.class);
    }

    @Override
    public synchronized UserSecurityState putIfNewer(UserSecurityState state, long ttlMs) {
        Objects.requireNonNull(state, "state");
        if (state.getUserId() == null || state.getUserId().isBlank()) {
            throw new IllegalArgumentException("userId required");
        }
        String key = RedisKeys.userSecurity(state.getUserId());
        UserSecurityState existing = support.get(key, UserSecurityState.class);
        if (existing != null && !isStrictlyNewer(state, existing)) {
            return existing;
        }
        Duration ttl = ttlMs > 0 ? Duration.ofMillis(ttlMs) : null;
        support.put(key, state, ttl);
        return state;
    }

    @Override
    public synchronized void evict(String userId) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        support.delete(RedisKeys.userSecurity(userId));
    }

    private static boolean isStrictlyNewer(UserSecurityState incoming, UserSecurityState existing) {
        if (incoming.getTokenVersion() != existing.getTokenVersion()) {
            return incoming.getTokenVersion() > existing.getTokenVersion();
        }
        return incoming.getUpdatedAt() > existing.getUpdatedAt();
    }
}
