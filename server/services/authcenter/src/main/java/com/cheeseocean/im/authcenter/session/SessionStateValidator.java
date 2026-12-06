package com.cheeseocean.im.authcenter.session;

import com.cheeseocean.im.authcenter.repository.SessionRepository;
import com.cheeseocean.im.authcenter.repository.UserSecurityRepository;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import org.springframework.stereotype.Component;

/**
 * 统一校验会话有效性、设备撤销代际及用户安全状态（封禁与 tokenVersion）。
 *
 * <p>集中维护认证读/签发/刷新/连接接入的会话校验规则，避免重复读取同一 session 状态。</p>
 */
@Component
public class SessionStateValidator {

    private final SessionRepository sessionRepository;
    private final UserSecurityRepository userSecurityRepository;

    public SessionStateValidator(
            SessionRepository sessionRepository,
            UserSecurityRepository userSecurityRepository) {
        this.sessionRepository = sessionRepository;
        this.userSecurityRepository = userSecurityRepository;
    }

    /**
     * 判断会话是否已被同设备后续撤销代际淘汰。
     */
    public boolean isDeviceGenerationRevoked(SessionPrincipal session) {
        if (session == null
                || session.getUserId() == null
                || session.getDeviceId() == null
                || session.getDeviceId().isBlank()) {
            return false;
        }
        long currentGeneration = sessionRepository.getDeviceGeneration(session.getUserId(), session.getDeviceId());
        return session.effectiveDeviceGeneration() < currentGeneration;
    }

    /**
     * 判断已加载会话当前是否仍处于有效状态。
     */
    public boolean isSessionValid(SessionPrincipal session) {
        return session != null
                && session.isActive()
                && !isDeviceGenerationRevoked(session)
                && !userSecurityRepository.isBanned(session.getUserId())
                && userSecurityRepository.matchesTokenVersion(session.getUserId(), session.getTokenVersion());
    }

    /**
     * 校验用户封禁状态与 tokenVersion；不满足时抛出 {@link IllegalStateException}。
     */
    public void validateUserSecurity(String userId, Long tokenVersion) {
        if (userSecurityRepository.isBanned(userId)) {
            throw new IllegalStateException("user banned");
        }
        if (tokenVersion == null || !userSecurityRepository.matchesTokenVersion(userId, tokenVersion)) {
            throw new IllegalStateException("token version mismatch");
        }
    }

    /**
     * 校验已加载的会话状态与目标 tokenVersion；不重复读取 session 本身。
     */
    public void validateSession(SessionPrincipal session, Long tokenVersion) {
        if (session == null || !session.isActive() || isDeviceGenerationRevoked(session)) {
            throw new IllegalStateException("session invalid");
        }
        validateUserSecurity(session.getUserId(), tokenVersion);
    }
}
