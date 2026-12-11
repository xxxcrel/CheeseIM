package com.cheeseocean.im.apiserver.controller;

import com.cheeseocean.im.apiserver.auth.AccessTokenSessionResolver;
import com.cheeseocean.im.apiserver.exception.ApiAuthorizationException;
import com.cheeseocean.im.apiserver.model.request.KickoffDeviceRequest;
import com.cheeseocean.im.apiserver.model.request.LogoutRequest;
import com.cheeseocean.im.common.api.connection.KickoffCommandService;
import com.cheeseocean.im.common.api.dto.user.KickoffCommand;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.api.user.UserSecurityService;
import com.cheeseocean.im.common.core.auth.ImTokenPrincipal;
import com.cheeseocean.im.common.core.store.auth.TokenRevocationStore;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 用户侧会话自助操作入口（登出、踢自己设备、踢自己全端）。
 *
 * <p>IM Token 签发统一由业务后端本地直签或经 {@code /api/server/tokens} 代签完成。</p>
 *
 * @author xxxcrel
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final TokenRevocationStore tokenRevocationStore;
    private final UserSecurityService userSecurityService;
    private final KickoffCommandService kickoffCommandService;

    public AuthController(
            ObjectProvider<TokenRevocationStore> tokenRevocationStoreProvider,
            UserSecurityService userSecurityService,
            KickoffCommandService kickoffCommandService) {
        this.tokenRevocationStore = tokenRevocationStoreProvider.getIfAvailable();
        this.userSecurityService = userSecurityService;
        this.kickoffCommandService = kickoffCommandService;
    }

    @PostMapping("/logout")
    public Map<String, Object> logout(
            SessionPrincipal session,
            HttpServletRequest httpRequest,
            @RequestBody(required = false) LogoutRequest request) {
        if (request != null && request.getSessionId() != null) {
            requireOwned(request.getSessionId(), session.getSessionId(), "session");
        }
        long ttlSeconds = 0L;
        if (httpRequest != null) {
            Object raw = httpRequest.getAttribute(AccessTokenSessionResolver.REQUEST_TOKEN_PRINCIPAL_ATTRIBUTE);
            if (raw instanceof ImTokenPrincipal tokenPrincipal) {
                ttlSeconds = tokenPrincipal.remainingTtlSeconds(System.currentTimeMillis());
            }
        }
        if (tokenRevocationStore != null) {
            tokenRevocationStore.revokeJti(session.getUserId(), session.getSessionId(), ttlSeconds);
        }
        kickoffCommandService.kickoffBySession(
                KickoffCommand.forSession(session.getUserId(), session.getSessionId(), "LOGOUT"));
        return Map.of("success", true);
    }

    @PostMapping("/devices/{deviceId}/kickoff")
    public Map<String, Object> kickoffDevice(
            SessionPrincipal session,
            @PathVariable String deviceId,
            @RequestBody(required = false) KickoffDeviceRequest request) {
        if (request != null && request.getUserId() != null) {
            requireOwned(request.getUserId(), session.getUserId(), "user");
        }
        long now = System.currentTimeMillis();
        if (tokenRevocationStore != null) {
            tokenRevocationStore.revokeDeviceBefore(session.getUserId(), deviceId, now);
        }
        kickoffCommandService.kickoffByDevice(
                KickoffCommand.forDevice(session.getUserId(), deviceId, "DEVICE_KICKOFF"));
        return Map.of("success", true);
    }

    @PostMapping("/kickoff-all/{userId}")
    public Map<String, Object> kickoffAll(
            SessionPrincipal session,
            @PathVariable String userId) {
        requireOwned(userId, session.getUserId(), "user");
        long now = System.currentTimeMillis();
        var state = userSecurityService.revokeAllBefore(session.getUserId(), now);
        if (tokenRevocationStore != null) {
            tokenRevocationStore.revokeAllBefore(session.getUserId(), state.getRevokedBeforeMs());
        }
        kickoffCommandService.kickoffByUser(
                KickoffCommand.forUser(session.getUserId(), "USER_KICKOFF_ALL"));
        return Map.of("success", true);
    }

    private void requireOwned(String requestedId, String principalId, String resourceType) {
        if (requestedId == null || !requestedId.equals(principalId)) {
            throw new ApiAuthorizationException(resourceType + " ownership mismatch");
        }
    }
}
