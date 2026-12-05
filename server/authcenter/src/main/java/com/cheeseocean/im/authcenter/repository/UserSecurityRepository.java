package com.cheeseocean.im.authcenter.repository;

import com.cheeseocean.im.authcenter.config.AuthCenterConfig;
import com.cheeseocean.im.common.api.session.UserSecurityState;
import com.cheeseocean.im.common.core.business.repository.UserSecurityStateRepository;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.store.session.UserSecurityStateStore;
import org.slf4j.Logger;
import org.springframework.stereotype.Repository;

/**
 * 用户安全状态仓储：以 Mongo 为权威真相源，以版本化专用 {@link UserSecurityStateStore} 为单调缓存。
 *
 * <p>回源与变更写回均经 {@code putIfNewer} 按 {@code (tokenVersion, updatedAt)} 原子比较，
 * 阻止慢回源或乱序写者覆盖较新的封禁/版本状态；存储读故障回源 Mongo，写故障兜底删除并向上抛错，
 * 避免故障静默延长旧授权。</p>
 */
@Repository
public class UserSecurityRepository {

    private static final Logger log = CommonLoggers.AUTHCENTER;
    private static final long INITIAL_TOKEN_VERSION = 1L;
    private static final long DEFAULT_SECURITY_CACHE_TTL_MS = 900_000L;

    private final UserSecurityStateStore securityStateStore;
    private final UserSecurityStateRepository userSecurityStateRepository;
    private final long securityCacheTtlMs;

    public UserSecurityRepository(UserSecurityStateStore securityStateStore,
                                  UserSecurityStateRepository userSecurityStateRepository,
                                  AuthCenterConfig authCenterConfig) {
        this.securityStateStore = securityStateStore;
        this.userSecurityStateRepository = userSecurityStateRepository;
        long configured = authCenterConfig == null ? DEFAULT_SECURITY_CACHE_TTL_MS
                : authCenterConfig.getSecurity().getSecurityCacheTtlMs();
        this.securityCacheTtlMs = configured > 0 ? configured : DEFAULT_SECURITY_CACHE_TTL_MS;
    }

    public boolean isBanned(String userId) {
        return loadState(userId).isBanned();
    }

    public long tokenVersion(String userId) {
        return loadState(userId).getTokenVersion();
    }

    public boolean matchesTokenVersion(String userId, Long tokenVersion) {
        if (tokenVersion == null) {
            return false;
        }
        return tokenVersion.equals(tokenVersion(userId));
    }

    public long bumpTokenVersion(String userId) {
        UserSecurityState state = userSecurityStateRepository.bumpTokenVersion(userId);
        propagateMutation(userId, state);
        return state.getTokenVersion();
    }

    public void setBanned(String userId, boolean banned) {
        UserSecurityState state = userSecurityStateRepository.setBanned(userId, banned);
        propagateMutation(userId, state);
    }

    private UserSecurityState loadState(String userId) {
        boolean storeReadable = true;
        try {
            UserSecurityState cached = securityStateStore.findByUserId(userId);
            if (cached != null) {
                return cached;
            }
        } catch (RuntimeException exception) {
            storeReadable = false;
            log.warn("Security state store read failed, falling back to Mongo: userId={}", userId, exception);
        }

        UserSecurityState authoritative = userSecurityStateRepository.findByUserId(userId)
                .orElseGet(() -> defaultState(userId));
        if (!storeReadable) {
            return authoritative;
        }
        try {
            UserSecurityState effective = securityStateStore.putIfNewer(authoritative, securityCacheTtlMs);
            return effective == null ? authoritative : effective;
        } catch (RuntimeException exception) {
            log.warn("Security state store backfill failed, returning authoritative Mongo state: userId={}",
                    userId, exception);
            return authoritative;
        }
    }

    private void propagateMutation(String userId, UserSecurityState state) {
        try {
            securityStateStore.putIfNewer(state, securityCacheTtlMs);
        } catch (RuntimeException exception) {
            try {
                securityStateStore.evict(userId);
            } catch (RuntimeException evictException) {
                exception.addSuppressed(evictException);
            }
            throw exception;
        }
    }

    private UserSecurityState defaultState(String userId) {
        UserSecurityState state = new UserSecurityState();
        state.setUserId(userId);
        state.setTokenVersion(INITIAL_TOKEN_VERSION);
        state.setBanned(false);
        state.setUpdatedAt(0L);
        return state;
    }
}
