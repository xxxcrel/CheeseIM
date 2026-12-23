package com.cheeseocean.im.postdesk.auth;

import com.cheeseocean.im.postdesk.exception.ApiAuthenticationException;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.core.auth.ImTokenAuthenticator;
import com.cheeseocean.im.common.core.auth.ImTokenPrincipal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class AccessTokenSessionResolverTest {

    private ImTokenAuthenticator authenticator;
    private AccessTokenSessionResolver resolver;

    @BeforeEach
    void setUp() {
        authenticator = mock(ImTokenAuthenticator.class);
        resolver = new AccessTokenSessionResolver(authenticator);
    }

    @Test
    void resolveShouldReturnActiveSession() {
        long now = System.currentTimeMillis();
        when(authenticator.authenticate("token-1")).thenReturn(
                new ImTokenPrincipal("u100", "dev-1", 1, "ios", "jti-1", now, now + 3600_000L));

        SessionPrincipal actual = resolver.resolve("Bearer token-1");

        assertEquals("u100", actual.getUserId());
        assertEquals("jti-1", actual.getSessionId());
        assertEquals("dev-1", actual.getDeviceId());
        verify(authenticator).authenticate("token-1");
    }

    @Test
    void resolveShouldRejectInvalidAuthorizationHeader() {
        ApiAuthenticationException ex = assertThrows(ApiAuthenticationException.class,
                () -> resolver.resolve("Basic token-1"));

        assertEquals("access token missing", ex.getMessage());
    }

    @Test
    void resolveShouldPropagateBannedAndNonCredentialRejectionsWhileWrappingCredentialFailure() {
        when(authenticator.authenticate("revoked")).thenThrow(new BusinessException(ErrorCode.AUTHENTICATION_FAILED));
        assertThrows(ApiAuthenticationException.class, () -> resolver.resolve("Bearer revoked"));

        when(authenticator.authenticate("expired")).thenThrow(new BusinessException(ErrorCode.TOKEN_INVALID));
        assertThrows(ApiAuthenticationException.class, () -> resolver.resolve("Bearer expired"));

        when(authenticator.authenticate("banned")).thenThrow(new BusinessException(ErrorCode.USER_BANNED));
        BusinessException banEx = assertThrows(BusinessException.class, () -> resolver.resolve("Bearer banned"));
        assertEquals(ErrorCode.USER_BANNED, banEx.getErrorCode());

        when(authenticator.authenticate("unavailable")).thenThrow(new BusinessException(ErrorCode.SERVICE_UNAVAILABLE));
        BusinessException unavailableEx = assertThrows(BusinessException.class, () -> resolver.resolve("Bearer unavailable"));
        assertEquals(ErrorCode.SERVICE_UNAVAILABLE, unavailableEx.getErrorCode());
    }
}
