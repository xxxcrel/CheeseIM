package com.cheeseocean.im.business.service.user;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.session.UserSecurityState;
import com.cheeseocean.im.common.api.user.UserSecurityService;
import com.cheeseocean.im.common.core.business.repository.UserSecurityStateRepository;
import com.cheeseocean.im.common.core.store.auth.TokenRevocationStore;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.ObjectProvider;

/**
 * 用户安全状态管理实现（Mongo 持久化 + Redis 单槽撤销状态同步）。
 *
 * @author xxxcrel
 */
@DubboService
public class UserSecurityServiceImpl implements UserSecurityService {

    private final UserSecurityStateRepository userSecurityStateRepository;
    private final TokenRevocationStore tokenRevocationStore;

    public UserSecurityServiceImpl(
            UserSecurityStateRepository userSecurityStateRepository,
            ObjectProvider<TokenRevocationStore> tokenRevocationStoreProvider) {
        this.userSecurityStateRepository = userSecurityStateRepository;
        this.tokenRevocationStore = tokenRevocationStoreProvider.getIfAvailable();
    }

    @Override
    public UserSecurityState getSecurityState(String userId) {
        requireUserId(userId);
        return userSecurityStateRepository.findByUserId(userId).orElseGet(() -> {
            UserSecurityState state = new UserSecurityState();
            state.setUserId(userId);
            state.setTokenVersion(1L);
            state.setBanned(false);
            state.setRevokedBeforeMs(0L);
            state.setUpdatedAt(0L);
            return state;
        });
    }

    @Override
    public UserSecurityState setBanned(String userId, boolean banned) {
        requireUserId(userId);
        UserSecurityState updated = userSecurityStateRepository.setBanned(userId, banned);
        if (tokenRevocationStore != null) {
            long effectiveAt = updated.getRevokedBeforeMs() > 0L
                    ? updated.getRevokedBeforeMs()
                    : System.currentTimeMillis();
            tokenRevocationStore.setBanned(userId, banned, effectiveAt);
        }
        return updated;
    }

    @Override
    public UserSecurityState revokeAllBefore(String userId, long revokedBeforeMs) {
        requireUserId(userId);
        long effectiveAt = revokedBeforeMs > 0L ? revokedBeforeMs : System.currentTimeMillis();
        UserSecurityState updated = userSecurityStateRepository.advanceRevokedBefore(userId, effectiveAt);
        if (tokenRevocationStore != null) {
            tokenRevocationStore.revokeAllBefore(userId, updated.getRevokedBeforeMs());
        }
        return updated;
    }

    private static void requireUserId(String userId) {
        if (userId == null || userId.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
    }
}
