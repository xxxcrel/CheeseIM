package com.cheeseocean.im.authcenter.session;

import com.cheeseocean.im.authcenter.auth.JwtTokenIssuer;
import com.cheeseocean.im.authcenter.config.AuthCenterConfig;
import com.cheeseocean.im.authcenter.identity.LoginIdentityVerifier;
import com.cheeseocean.im.authcenter.identity.VerifiedLoginIdentity;
import com.cheeseocean.im.authcenter.repository.RefreshTokenRepository;
import com.cheeseocean.im.authcenter.repository.SessionRepository;
import com.cheeseocean.im.authcenter.repository.UserSecurityRepository;
import com.cheeseocean.im.common.api.auth.AuthenticationCommand;
import com.cheeseocean.im.common.api.auth.AuthenticationResult;
import com.cheeseocean.im.common.api.auth.AuthenticationService;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.api.enums.SessionStatus;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.api.session.SessionRevocationService;
import com.cheeseocean.im.common.core.store.session.refresh.RefreshTokenStateStore;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
@DubboService
public class SessionLifecycleService implements AuthenticationService {

    private final SessionRepository sessionRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final UserSecurityRepository userSecurityRepository;
    private final SessionTicketService sessionTicketService;
    private final JwtTokenIssuer jwtTokenIssuer;
    private final SessionRevocationService sessionRevocationService;
    private final AuthCenterConfig authCenterConfig;
    private final LoginIdentityVerifier loginIdentityVerifier;
    private final SessionStateValidator sessionStateValidator;

    @Autowired
    public SessionLifecycleService(
            SessionRepository sessionRepository,
            RefreshTokenRepository refreshTokenRepository,
            UserSecurityRepository userSecurityRepository,
            SessionTicketService sessionTicketService,
            JwtTokenIssuer jwtTokenIssuer,
            SessionRevocationService sessionRevocationService,
            AuthCenterConfig authCenterConfig,
            LoginIdentityVerifier loginIdentityVerifier,
            SessionStateValidator sessionStateValidator) {
        this.sessionRepository = sessionRepository;
        this.refreshTokenRepository = refreshTokenRepository;
        this.userSecurityRepository = userSecurityRepository;
        this.sessionTicketService = sessionTicketService;
        this.jwtTokenIssuer = jwtTokenIssuer;
        this.sessionRevocationService = sessionRevocationService;
        this.authCenterConfig = authCenterConfig;
        this.loginIdentityVerifier = loginIdentityVerifier;
        this.sessionStateValidator = sessionStateValidator;
    }

    SessionLifecycleService(
            SessionRepository sessionRepository,
            RefreshTokenRepository refreshTokenRepository,
            UserSecurityRepository userSecurityRepository,
            SessionTicketService sessionTicketService,
            JwtTokenIssuer jwtTokenIssuer,
            SessionRevocationService sessionRevocationService,
            AuthCenterConfig authCenterConfig,
            LoginIdentityVerifier loginIdentityVerifier) {
        this(sessionRepository, refreshTokenRepository, userSecurityRepository, sessionTicketService,
                jwtTokenIssuer, sessionRevocationService, authCenterConfig, loginIdentityVerifier,
                new SessionStateValidator(sessionRepository, userSecurityRepository));
    }

    public AuthenticationResult login(AuthenticationCommand request) {
        validateLoginContext(request);
        VerifiedLoginIdentity identity = loginIdentityVerifier.verify(request);
        String userId = identity.userId();
        if (userSecurityRepository.isBanned(userId)) {
            throw new BusinessException(ErrorCode.AUTHENTICATION_FAILED);
        }

        long tokenVersion = userSecurityRepository.tokenVersion(userId);
        long deviceGeneration = sessionRepository.getDeviceGeneration(userId, request.getDeviceId());
        String platform = PlatformType.fromCode(request.getPlatformId()).getWireName();
        SessionPrincipal session = sessionTicketService.buildLoginSession(
                userId,
                request.getDeviceId(),
                platform,
                request.getClientVersion(),
                tokenVersion,
                deviceGeneration);

        long nowMillis = System.currentTimeMillis();
        RefreshTokenStateStore.IssuedToken issuedToken = refreshTokenRepository.createFamily(
                session.getSessionId(),
                authCenterConfig.getRefreshToken().getTtlMs(),
                nowMillis);
        session.setRefreshTokenFamilyId(issuedToken.familyId());
        session.setRefreshTokenExpireAt(issuedToken.expiresAt());
        try {
            JwtTokenIssuer.TokenPair tokenPair = jwtTokenIssuer.issue(
                    session,
                    issuedToken.refreshToken(),
                    issuedToken.expiresAt());
            boolean registered = sessionRepository.saveForDeviceGeneration(session, deviceGeneration);
            if (!registered) {
                session.setStatus(SessionStatus.REVOKED);
                sessionRepository.updateSession(session);
                refreshTokenRepository.revokeFamily(issuedToken.familyId());
                throw new BusinessException(ErrorCode.AUTHENTICATION_FAILED);
            }
            return buildResult(session, tokenPair);
        } catch (RuntimeException exception) {
            refreshTokenRepository.revokeFamily(issuedToken.familyId());
            throw exception;
        }
    }

    /**
     * 在一次性 assertion 被消费前完成设备上下文校验，避免参数错误烧掉合法凭据。
     */
    private void validateLoginContext(AuthenticationCommand request) {
        if (request == null
                || request.getDeviceId() == null || request.getDeviceId().isBlank()
                || PlatformType.fromCode(request.getPlatformId()) == PlatformType.UNKNOWN) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
    }

    public AuthenticationResult refresh(String refreshToken) {
        if (refreshToken == null || refreshToken.isBlank()) {
            throw new IllegalStateException("refresh token invalid");
        }

        long nowMillis = System.currentTimeMillis();
        RefreshTokenStateStore.Rotation rotation = refreshTokenRepository.rotate(refreshToken, nowMillis);
        if (rotation.status() == RefreshTokenStateStore.RotationStatus.REUSED) {
            compromiseSession(rotation.sessionId());
            throw new IllegalStateException("refresh token reuse detected");
        }
        if (rotation.status() != RefreshTokenStateStore.RotationStatus.ROTATED) {
            throw new IllegalStateException("refresh token invalid");
        }

        try {
            SessionPrincipal session = requireValidSession(rotation.sessionId(), rotation.familyId());
            JwtTokenIssuer.TokenPair tokenPair = jwtTokenIssuer.issue(
                    session,
                    rotation.refreshToken(),
                    rotation.expiresAt());
            return buildResult(session, tokenPair);
        } catch (RuntimeException exception) {
            refreshTokenRepository.revokeFamily(rotation.familyId());
            throw exception;
        }
    }

    private SessionPrincipal requireValidSession(String sessionId, String familyId) {
        SessionPrincipal session = sessionRepository.findBySessionId(sessionId);
        if (session == null) {
            throw new IllegalStateException("session invalid");
        }
        if (!familyId.equals(session.getRefreshTokenFamilyId())) {
            throw new IllegalStateException("refresh token family mismatch");
        }
        sessionStateValidator.validateSession(session, session.getTokenVersion());
        return session;
    }

    private void compromiseSession(String sessionId) {
        if (sessionId != null && !sessionId.isBlank()) {
            sessionRevocationService.revokeSession(sessionId, "refresh token reuse detected");
        }
    }

    private AuthenticationResult buildResult(SessionPrincipal session, JwtTokenIssuer.TokenPair tokenPair) {
        AuthenticationResult response = new AuthenticationResult();
        response.setUserId(session.getUserId());
        response.setSessionId(session.getSessionId());
        response.setAccessToken(tokenPair.getAccessToken());
        response.setRefreshToken(tokenPair.getRefreshToken());
        response.setAccessExpireAt(tokenPair.getAccessExpireAt());
        response.setRefreshExpireAt(tokenPair.getRefreshExpireAt());
        return response;
    }

    public void logout(String sessionId) {
        sessionRevocationService.revokeSession(sessionId, "logout");
    }

    public void kickoffDevice(String userId, String deviceId) {
        sessionRevocationService.revokeDeviceSession(userId, deviceId, "device kicked");
    }

    public void kickoffAll(String userId) {
        sessionRevocationService.revokeUserSessions(userId, "kickoff all");
    }
}
