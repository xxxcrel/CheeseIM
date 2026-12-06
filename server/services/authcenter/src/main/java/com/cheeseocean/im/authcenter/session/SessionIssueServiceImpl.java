package com.cheeseocean.im.authcenter.session;

import com.cheeseocean.im.authcenter.auth.AccessTokenPrincipal;
import com.cheeseocean.im.authcenter.auth.AccessTokenService;
import com.cheeseocean.im.authcenter.repository.SessionRepository;
import com.cheeseocean.im.authcenter.repository.UserSecurityRepository;
import com.cheeseocean.im.common.api.dto.user.WsTicketPrincipal;
import com.cheeseocean.im.common.api.session.SessionIssueService;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
@DubboService
public class SessionIssueServiceImpl implements SessionIssueService {

    private final AccessTokenService accessTokenService;
    private final SessionTicketService sessionTicketService;
    private final SessionRepository sessionRepository;
    private final SessionStateValidator sessionStateValidator;

    @Autowired
    public SessionIssueServiceImpl(
            AccessTokenService accessTokenService,
            SessionTicketService sessionTicketService,
            SessionRepository sessionRepository,
            SessionStateValidator sessionStateValidator) {
        this.accessTokenService = accessTokenService;
        this.sessionTicketService = sessionTicketService;
        this.sessionRepository = sessionRepository;
        this.sessionStateValidator = sessionStateValidator;
    }

    SessionIssueServiceImpl(
            AccessTokenService accessTokenService,
            SessionTicketService sessionTicketService,
            SessionRepository sessionRepository,
            UserSecurityRepository userSecurityRepository) {
        this(accessTokenService, sessionTicketService, sessionRepository,
                new SessionStateValidator(sessionRepository, userSecurityRepository));
    }

    @Override
    public WsTicketPrincipal issueWsTicket(String accessToken, String deviceId, String platform, String clientVersion) {
        AccessTokenPrincipal principal = accessTokenService.validate(accessToken);
        SessionPrincipal session = resolveSession(principal, deviceId, platform, clientVersion);

        WsTicketPrincipal ticket = sessionTicketService.buildTicket(session);
        sessionRepository.saveWsTicket(ticket, sessionTicketService.wsTicketTtlMs());
        return ticket;
    }

    @Override
    public WsTicketPrincipal consumeWsTicket(String ticket) {
        return sessionRepository.consumeWsTicket(ticket);
    }

    private SessionPrincipal resolveSession(AccessTokenPrincipal principal, String deviceId, String platform, String clientVersion) {
        if (principal.getSessionId() == null || principal.getSessionId().isBlank()) {
            sessionStateValidator.validateUserSecurity(principal.getUserId(), principal.getTokenVersion());
            return sessionTicketService.buildSession(principal, deviceId, platform, clientVersion);
        }
        SessionPrincipal session = sessionRepository.findBySessionId(principal.getSessionId());
        sessionStateValidator.validateSession(session, principal.getTokenVersion());
        return session;
    }
}
