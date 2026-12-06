package com.cheeseocean.im.authcenter.session;

import com.cheeseocean.im.authcenter.repository.SessionRepository;
import com.cheeseocean.im.authcenter.repository.UserSecurityRepository;
import com.cheeseocean.im.common.api.dto.user.WsTicketPrincipal;
import com.cheeseocean.im.common.api.enums.SessionStatus;
import com.cheeseocean.im.common.api.session.SessionIssueService;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.api.session.SessionQueryService;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class ConnectionAuthServiceImplTest {

    @Test
    void authenticateWsTicketLoadsSessionOnceAndValidatesViaSessionStateValidator() {
        SessionIssueService issueService = mock(SessionIssueService.class);
        SessionQueryService queryService = mock(SessionQueryService.class);
        SessionRepository sessionRepository = mock(SessionRepository.class);
        UserSecurityRepository userSecurityRepository = mock(UserSecurityRepository.class);
        SessionStateValidator validator = new SessionStateValidator(sessionRepository, userSecurityRepository);

        WsTicketPrincipal ticket = new WsTicketPrincipal();
        ticket.setSessionId("sess:1");
        ticket.setTokenVersion(2L);
        ticket.setExpireAt(System.currentTimeMillis() + 60_000L);
        when(issueService.consumeWsTicket("t-1")).thenReturn(ticket);

        SessionPrincipal session = new SessionPrincipal();
        session.setSessionId("sess:1");
        session.setUserId("u1");
        session.setDeviceId("d1");
        session.setStatus(SessionStatus.ACTIVE);
        session.setTokenVersion(2L);
        session.setDeviceGeneration(1L);
        when(queryService.getBySessionId("sess:1")).thenReturn(session);
        when(sessionRepository.getDeviceGeneration("u1", "d1")).thenReturn(1L);
        when(userSecurityRepository.isBanned("u1")).thenReturn(false);
        when(userSecurityRepository.matchesTokenVersion("u1", 2L)).thenReturn(true);

        ConnectionAuthServiceImpl service = new ConnectionAuthServiceImpl(issueService, queryService, validator);

        SessionPrincipal result = service.authenticateWsTicket("t-1");

        assertThat(result).isSameAs(session);
        verify(queryService, times(1)).getBySessionId("sess:1");
        verifyNoMoreInteractions(queryService);
    }

    @Test
    void authenticateWsTicketRejectsRevokedDeviceGeneration() {
        SessionIssueService issueService = mock(SessionIssueService.class);
        SessionQueryService queryService = mock(SessionQueryService.class);
        SessionRepository sessionRepository = mock(SessionRepository.class);
        UserSecurityRepository userSecurityRepository = mock(UserSecurityRepository.class);
        SessionStateValidator validator = new SessionStateValidator(sessionRepository, userSecurityRepository);

        WsTicketPrincipal ticket = new WsTicketPrincipal();
        ticket.setSessionId("sess:1");
        ticket.setTokenVersion(2L);
        ticket.setExpireAt(System.currentTimeMillis() + 60_000L);
        when(issueService.consumeWsTicket("t-1")).thenReturn(ticket);

        SessionPrincipal session = new SessionPrincipal();
        session.setSessionId("sess:1");
        session.setUserId("u1");
        session.setDeviceId("d1");
        session.setStatus(SessionStatus.ACTIVE);
        session.setTokenVersion(2L);
        session.setDeviceGeneration(1L);
        when(queryService.getBySessionId("sess:1")).thenReturn(session);
        when(sessionRepository.getDeviceGeneration("u1", "d1")).thenReturn(2L);

        ConnectionAuthServiceImpl service = new ConnectionAuthServiceImpl(issueService, queryService, validator);

        assertThatThrownBy(() -> service.authenticateWsTicket("t-1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("session invalid");
    }
}
