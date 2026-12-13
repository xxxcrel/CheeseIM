package com.cheeseocean.im.common.core.auth;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.core.store.auth.TokenRevocationStore;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 验证无状态 IM Token 签发、HS256 双密钥平滑轮换、过期校验与撤销语义。
 *
 * @author xxxcrel
 */
class ImTokenServiceTest {

    private static final String OLD_SECRET = "old-im-token-secret-at-least-32-bytes-long-001!";
    private static final String NEW_SECRET = "new-im-token-secret-at-least-32-bytes-long-002!";

    @Test
    void shouldIssueVerifyAndSupportDualKeyRotation() {
        ImTokenProperties oldProps = new ImTokenProperties();
        oldProps.setSecret(OLD_SECRET);
        oldProps.setIssuer("cheeseim");
        ImTokenService oldIssuer = new ImTokenService(oldProps);

        ImTokenService.IssuedToken oldIssued = oldIssuer.issue("u100", "ios-dev-1", 1, 3600);
        assertNotNull(oldIssued.token());

        // 切换到新密钥，同时把旧密钥放到 previousSecret 实现零停机轮换。
        ImTokenProperties rotatedProps = new ImTokenProperties();
        rotatedProps.setSecret(NEW_SECRET);
        rotatedProps.setPreviousSecret(OLD_SECRET);
        rotatedProps.setIssuer("cheeseim");
        ImTokenService rotatedService = new ImTokenService(rotatedProps);

        ImTokenPrincipal verifiedOld = rotatedService.parseAndVerify(oldIssued.token());
        assertEquals("u100", verifiedOld.userId());
        assertEquals("ios-dev-1", verifiedOld.deviceId());
        assertEquals(1, verifiedOld.platformId());
        assertEquals("ios", verifiedOld.platformName());
        assertEquals(oldIssued.jti(), verifiedOld.jti());

        ImTokenService.IssuedToken newIssued = rotatedService.issue("u200", "web-dev-2", 5, 3600);
        ImTokenPrincipal verifiedNew = rotatedService.parseAndVerify(newIssued.token());
        assertEquals("u200", verifiedNew.userId());
        assertEquals("web", verifiedNew.platformName());

        // 下线旧密钥后，旧密钥签发的 Token 立即失效。
        ImTokenProperties finalProps = new ImTokenProperties();
        finalProps.setSecret(NEW_SECRET);
        finalProps.setIssuer("cheeseim");
        ImTokenService finalService = new ImTokenService(finalProps);
        assertThrows(BusinessException.class, () -> finalService.parseAndVerify(oldIssued.token()));
        assertEquals("u200", finalService.parseAndVerify(newIssued.token()).userId());
    }

    @Test
    void authenticatorShouldEnforceBanAllBeforeDeviceBeforeAndJtiRevocation() {
        ImTokenProperties props = new ImTokenProperties();
        props.setSecret(NEW_SECRET);
        ImTokenService tokenService = new ImTokenService(props);
        ImTokenService.IssuedToken issued = tokenService.issue("u100", "dev-1", 1, 3600);

        TokenRevocationStore revocationStore = mock(TokenRevocationStore.class);
        ImTokenAuthenticator authenticator = new ImTokenAuthenticator(tokenService, revocationStore);

        // 正常用户无撤销记录 -> 通过
        when(revocationStore.check("u100", "dev-1", issued.jti())).thenReturn(TokenRevocationStore.RevocationStatus.NONE);
        assertEquals("u100", authenticator.authenticate(issued.token()).userId());

        // 封禁 -> USER_BANNED
        when(revocationStore.check("u100", "dev-1", issued.jti()))
                .thenReturn(new TokenRevocationStore.RevocationStatus(true, 0L, 0L, false));
        BusinessException banEx = assertThrows(BusinessException.class, () -> authenticator.authenticate(issued.token()));
        assertEquals(ErrorCode.USER_BANNED, banEx.getErrorCode());

        // 撤销记录 TTL 下界不得小于 maxTtlSeconds + allowedClockSkewSeconds，防止 Token 复活。
        ImTokenProperties shortRevocation = new ImTokenProperties();
        shortRevocation.setMaxTtlSeconds(604_800L);
        shortRevocation.setAllowedClockSkewSeconds(30L);
        shortRevocation.setRevocationTtlSeconds(86_400L);
        assertEquals(604_830L, shortRevocation.getEffectiveRevocationTtlSeconds());

        // 全端时间水位高于签发时间 -> 拒绝
        when(revocationStore.check("u100", "dev-1", issued.jti()))
                .thenReturn(new TokenRevocationStore.RevocationStatus(false, issued.issuedAtMs() + 10L, 0L, false));
        BusinessException allEx = assertThrows(BusinessException.class, () -> authenticator.authenticate(issued.token()));
        assertEquals(ErrorCode.AUTHENTICATION_FAILED, allEx.getErrorCode());

        // 设备时间水位高于签发时间 -> 拒绝
        when(revocationStore.check("u100", "dev-1", issued.jti()))
                .thenReturn(new TokenRevocationStore.RevocationStatus(false, 0L, issued.issuedAtMs() + 10L, false));
        BusinessException devEx = assertThrows(BusinessException.class, () -> authenticator.authenticate(issued.token()));
        assertEquals(ErrorCode.AUTHENTICATION_FAILED, devEx.getErrorCode());

        // 单条 jti 登出 -> 拒绝
        when(revocationStore.check("u100", "dev-1", issued.jti()))
                .thenReturn(new TokenRevocationStore.RevocationStatus(false, 0L, 0L, true));
        BusinessException jtiEx = assertThrows(BusinessException.class, () -> authenticator.authenticate(issued.token()));
        assertEquals(ErrorCode.AUTHENTICATION_FAILED, jtiEx.getErrorCode());
    }

    @Test
    void shouldRejectTokenMissingIssuerWhenExpectedIssuerIsConfigured() {
        ImTokenProperties noIssuerProps = new ImTokenProperties();
        noIssuerProps.setSecret(NEW_SECRET);
        noIssuerProps.setIssuer("");
        ImTokenService unsignedIssuerService = new ImTokenService(noIssuerProps);
        ImTokenService.IssuedToken issuedWithoutIss = unsignedIssuerService.issue("u100", "dev-1", 1, 3600);

        ImTokenProperties strictProps = new ImTokenProperties();
        strictProps.setSecret(NEW_SECRET);
        strictProps.setIssuer("cheeseim");
        ImTokenService strictVerifier = new ImTokenService(strictProps);

        BusinessException ex = assertThrows(
                BusinessException.class, () -> strictVerifier.parseAndVerify(issuedWithoutIss.token()));
        assertEquals(ErrorCode.TOKEN_INVALID, ex.getErrorCode());
    }
}
