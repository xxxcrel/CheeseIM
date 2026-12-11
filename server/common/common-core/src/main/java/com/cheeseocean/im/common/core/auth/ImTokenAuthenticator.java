package com.cheeseocean.im.common.core.auth;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.core.store.auth.TokenRevocationStore;

/**
 * 统一 IM Token 认证器（供 api-server 与 postoffice 本地调用，零跨进程鉴权 RPC）。
 *
 * @author xxxcrel
 */
public class ImTokenAuthenticator {

    private final ImTokenService tokenService;
    private final TokenRevocationStore revocationStore;

    public ImTokenAuthenticator(ImTokenService tokenService, TokenRevocationStore revocationStore) {
        this.tokenService = tokenService;
        this.revocationStore = revocationStore;
    }

    public ImTokenPrincipal authenticate(String rawToken) {
        ImTokenPrincipal principal = tokenService.parseAndVerify(rawToken);
        verifyNotRevoked(principal);
        return principal;
    }

    public void verifyNotRevoked(ImTokenPrincipal principal) {
        if (principal == null) {
            throw new BusinessException(ErrorCode.TOKEN_INVALID);
        }
        if (System.currentTimeMillis() >= principal.expiresAtMs()) {
            throw new BusinessException(ErrorCode.TOKEN_INVALID);
        }
        if (revocationStore == null) {
            return;
        }
        TokenRevocationStore.RevocationStatus status = revocationStore.check(
                principal.userId(), principal.deviceId(), principal.jti());
        if (status == null) {
            return;
        }
        if (status.banned()) {
            throw new BusinessException(ErrorCode.USER_BANNED);
        }
        if (status.jtiRevoked()) {
            throw new BusinessException(ErrorCode.AUTHENTICATION_FAILED);
        }
        if (status.revokedBeforeMs() > 0L && principal.issuedAtMs() < status.revokedBeforeMs()) {
            throw new BusinessException(ErrorCode.AUTHENTICATION_FAILED);
        }
        if (status.deviceRevokedBeforeMs() > 0L && principal.issuedAtMs() < status.deviceRevokedBeforeMs()) {
            throw new BusinessException(ErrorCode.AUTHENTICATION_FAILED);
        }
    }
}
