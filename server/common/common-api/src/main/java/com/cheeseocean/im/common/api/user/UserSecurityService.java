package com.cheeseocean.im.common.api.user;

import com.cheeseocean.im.common.api.session.UserSecurityState;

/**
 * 用户安全状态服务契约（封禁与全端令牌撤销水位持久化）。
 *
 * @author xxxcrel
 */
public interface UserSecurityService {

    UserSecurityState getSecurityState(String userId);

    UserSecurityState setBanned(String userId, boolean banned);

    UserSecurityState revokeAllBefore(String userId, long revokedBeforeMs);
}
