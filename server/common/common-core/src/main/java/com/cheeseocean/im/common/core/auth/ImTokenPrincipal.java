package com.cheeseocean.im.common.core.auth;

import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.api.enums.SessionStatus;
import com.cheeseocean.im.common.api.session.SessionPrincipal;

/**
 * 通过验签与撤销检查后的已认证 IM Token 主体。
 *
 * @author xxxcrel
 */
public record ImTokenPrincipal(
        String userId,
        String deviceId,
        int platformId,
        String platformName,
        String jti,
        long issuedAtMs,
        long expiresAtMs) {

    public SessionPrincipal toSessionPrincipal() {
        SessionPrincipal principal = new SessionPrincipal();
        principal.setUserId(userId);
        principal.setSessionId(jti);
        principal.setDeviceId(deviceId);
        principal.setPlatform(platformName != null && !platformName.isBlank()
                ? platformName
                : PlatformType.fromCode(platformId).getWireName());
        principal.setStatus(SessionStatus.ACTIVE);
        principal.setLoginAt(issuedAtMs);
        principal.setExpiresAt(expiresAtMs);
        principal.setLastActiveAt(System.currentTimeMillis());
        return principal;
    }

    public long remainingTtlSeconds(long nowMs) {
        long diffMs = expiresAtMs - nowMs;
        return diffMs <= 0L ? 0L : Math.max(1L, (diffMs + 999L) / 1000L);
    }
}
