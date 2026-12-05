package com.cheeseocean.im.authcenter.session;

import com.cheeseocean.im.common.api.connection.KickoffCommandService;
import com.cheeseocean.im.common.api.session.SessionRevocationService;
import com.cheeseocean.im.authcenter.repository.RefreshTokenRepository;
import com.cheeseocean.im.authcenter.repository.SessionRepository;
import com.cheeseocean.im.authcenter.repository.UserSecurityRepository;
import com.cheeseocean.im.authcenter.config.AuthCenterConfig;
import com.cheeseocean.im.common.api.dto.user.KickoffCommand;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.api.enums.SessionStatus;
import com.cheeseocean.im.common.core.store.session.SessionStateStore;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.stereotype.Service;

import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

@Service
@DubboService
public class SessionRevocationServiceImpl implements SessionRevocationService {

    private static final long DEVICE_GENERATION_GRACE_TTL_MS = 86_400_000L;

    private final SessionRepository sessionRepository;
    private final UserSecurityRepository userSecurityRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final AuthCenterConfig authCenterConfig;

    @DubboReference(check = false, retries = 0)
    private KickoffCommandService kickoffCommandService;

    public SessionRevocationServiceImpl(SessionRepository sessionRepository,
                                        UserSecurityRepository userSecurityRepository,
                                        RefreshTokenRepository refreshTokenRepository,
                                        AuthCenterConfig authCenterConfig) {
        this.sessionRepository = sessionRepository;
        this.userSecurityRepository = userSecurityRepository;
        this.refreshTokenRepository = refreshTokenRepository;
        this.authCenterConfig = authCenterConfig;
    }

    @Override
    public void revokeSession(String sessionId, String reason) {
        SessionPrincipal session = sessionRepository.findBySessionId(sessionId);
        if (session == null) {
            return;
        }
        session.setStatus(SessionStatus.REVOKED);
        if (session.getRefreshTokenExpireAt() == null) {
            // 发布前创建的存量 session 没有 family 绝对期限，按 access token 最大存活期保留撤销态。
            sessionRepository.updateSession(session, authCenterConfig.getSecurity().getTokenExpiration());
        } else {
            sessionRepository.updateSession(session);
        }
        refreshTokenRepository.revokeFamily(session.getRefreshTokenFamilyId());
        if (session.getUserId() != null && session.getDeviceId() != null) {
            sessionRepository.removeDeviceSessionIndex(session.getUserId(), session.getDeviceId(), sessionId);
        }

        KickoffCommand command = new KickoffCommand();
        command.setSessionId(sessionId);
        command.setReason(reason);
        kickoffCommandService.kickoffBySession(command);
    }

    @Override
    public void revokeUserSessions(String userId, String reason) {
        userSecurityRepository.bumpTokenVersion(userId);
        for (SessionPrincipal session : sessionRepository.findByUserId(userId)) {
            revokeSession(session.getSessionId(), reason);
        }
    }

    @Override
    public void revokeDeviceSession(String userId, String deviceId, String reason) {
        if (userId == null || userId.isBlank() || deviceId == null || deviceId.isBlank()) {
            return;
        }
        long generationTtlMs = Math.max(
                authCenterConfig.getRefreshToken().getTtlMs(),
                authCenterConfig.getSecurity().getTokenExpiration()) + DEVICE_GENERATION_GRACE_TTL_MS;
        SessionStateStore.DeviceRevocationSnapshot snapshot =
                sessionRepository.advanceDeviceGeneration(userId, deviceId, generationTtlMs);
        long fenceGeneration = snapshot == null ? 0L : snapshot.generation();

        Set<String> candidateSessionIds = new LinkedHashSet<>();
        if (snapshot != null) {
            candidateSessionIds.addAll(snapshot.sessionIds());
        }
        // 兼容滚动升级前的存量会话（尚未写入 deviceSessions 集合，但位于 userSessions 中）。
        for (SessionPrincipal session : sessionRepository.findByUserId(userId)) {
            if (session != null && Objects.equals(deviceId, session.getDeviceId())
                    && session.getSessionId() != null) {
                candidateSessionIds.add(session.getSessionId());
            }
        }

        for (String sessionId : candidateSessionIds) {
            SessionPrincipal session = sessionRepository.findBySessionId(sessionId);
            if (session == null) {
                sessionRepository.removeDeviceSessionIndex(userId, deviceId, sessionId);
                continue;
            }
            if (!Objects.equals(deviceId, session.getDeviceId())) {
                continue;
            }
            // 仅撤销代际早于本次推进边界的会话，保留推进后新完成的登录会话。
            if (fenceGeneration > 0L && session.effectiveDeviceGeneration() >= fenceGeneration) {
                continue;
            }
            revokeSession(sessionId, reason);
        }
    }
}
