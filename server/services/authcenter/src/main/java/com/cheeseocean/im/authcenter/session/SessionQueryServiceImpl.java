package com.cheeseocean.im.authcenter.session;

import com.cheeseocean.im.authcenter.auth.AccessTokenPrincipal;
import com.cheeseocean.im.authcenter.auth.AccessTokenService;
import com.cheeseocean.im.authcenter.repository.SessionRepository;
import com.cheeseocean.im.authcenter.repository.UserSecurityRepository;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.api.session.SessionQueryService;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
@DubboService
public class SessionQueryServiceImpl implements SessionQueryService {

    private final SessionRepository sessionRepository;
    private final AccessTokenService accessTokenService;
    private final SessionTicketService sessionTicketService;
    private final UserSecurityRepository userSecurityRepository;
    private final SessionStateValidator sessionStateValidator;

    @Autowired
    public SessionQueryServiceImpl(
            SessionRepository sessionRepository,
            AccessTokenService accessTokenService,
            SessionTicketService sessionTicketService,
            UserSecurityRepository userSecurityRepository,
            SessionStateValidator sessionStateValidator) {
        this.sessionRepository = sessionRepository;
        this.accessTokenService = accessTokenService;
        this.sessionTicketService = sessionTicketService;
        this.userSecurityRepository = userSecurityRepository;
        this.sessionStateValidator = sessionStateValidator;
    }

    SessionQueryServiceImpl(
            SessionRepository sessionRepository,
            AccessTokenService accessTokenService,
            SessionTicketService sessionTicketService,
            UserSecurityRepository userSecurityRepository) {
        this(sessionRepository, accessTokenService, sessionTicketService, userSecurityRepository,
                new SessionStateValidator(sessionRepository, userSecurityRepository));
    }

    @Override
    public SessionPrincipal getByAccessToken(String accessToken) {
        AccessTokenPrincipal principal = accessTokenService.validate(accessToken);
        if (principal.getSessionId() != null && !principal.getSessionId().isBlank()) {
            SessionPrincipal cached = getBySessionId(principal.getSessionId());
            sessionStateValidator.validateSession(cached, principal.getTokenVersion());
            return cached;
        }
        // 仅兼容尚未携带 sid 的历史 access token；新 token 的 session 状态必须以服务端存储为准。
        sessionStateValidator.validateUserSecurity(principal.getUserId(), principal.getTokenVersion());
        return sessionTicketService.buildSession(principal, principal.getDeviceId(), principal.getPlatform(), null);
    }

    @Override
    public SessionPrincipal getBySessionId(String sessionId) {
        return sessionRepository.findBySessionId(sessionId);
    }

    @Override
    public boolean isSessionValid(String sessionId) {
        return sessionStateValidator.isSessionValid(getBySessionId(sessionId));
    }

    @Override
    public boolean isUserBanned(String userId) {
        return userSecurityRepository.isBanned(userId);
    }

    @Override
    public boolean matchesTokenVersion(String sessionId, Long tokenVersion) {
        SessionPrincipal session = getBySessionId(sessionId);
        if (session == null || tokenVersion == null) {
            return false;
        }
        return userSecurityRepository.matchesTokenVersion(session.getUserId(), tokenVersion);
    }
}
