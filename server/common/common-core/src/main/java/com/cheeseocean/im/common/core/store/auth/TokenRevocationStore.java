package com.cheeseocean.im.common.core.store.auth;

/**
 * 无状态 IM Token 撤销与封禁状态存储端口。
 *
 * <p>仅记录发生封禁、踢线或主动登出的用户撤销水位，正常用户不占存储空间。</p>
 *
 * @author xxxcrel
 */
public interface TokenRevocationStore {

    RevocationStatus check(String userId, String deviceId, String jti);

    void setBanned(String userId, boolean banned, long effectiveAtMs);

    void revokeAllBefore(String userId, long beforeMs);

    void revokeDeviceBefore(String userId, String deviceId, long beforeMs);

    void revokeJti(String userId, String jti, long ttlSeconds);

    record RevocationStatus(
            boolean banned,
            long revokedBeforeMs,
            long deviceRevokedBeforeMs,
            boolean jtiRevoked) {

        public static final RevocationStatus NONE = new RevocationStatus(false, 0L, 0L, false);
    }
}
