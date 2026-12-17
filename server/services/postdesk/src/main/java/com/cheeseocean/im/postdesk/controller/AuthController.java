package com.cheeseocean.im.postdesk.controller;

import com.cheeseocean.im.common.api.connection.KickoffCommandService;
import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.dto.user.KickoffCommand;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.api.route.OnlineRouteQueryService;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.api.user.UserSecurityService;
import com.cheeseocean.im.common.core.auth.ImTokenPrincipal;
import com.cheeseocean.im.common.core.store.auth.TokenRevocationStore;
import com.cheeseocean.im.postdesk.auth.AccessTokenSessionResolver;
import com.cheeseocean.im.postdesk.exception.ApiAuthorizationException;
import com.cheeseocean.im.postdesk.model.request.KickoffDeviceRequest;
import com.cheeseocean.im.postdesk.model.request.LogoutRequest;
import com.cheeseocean.im.postdesk.model.response.OnlineDeviceResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 用户侧会话自助操作入口（登出、在线设备列表、踢自己设备、踢自己全端）。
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
    private final OnlineRouteQueryService onlineRouteQueryService;

    @Autowired
    public AuthController(
            ObjectProvider<TokenRevocationStore> tokenRevocationStoreProvider,
            UserSecurityService userSecurityService,
            KickoffCommandService kickoffCommandService,
            OnlineRouteQueryService onlineRouteQueryService) {
        this.tokenRevocationStore = tokenRevocationStoreProvider.getIfAvailable();
        this.userSecurityService = userSecurityService;
        this.kickoffCommandService = kickoffCommandService;
        this.onlineRouteQueryService = onlineRouteQueryService;
    }

    /** 兼容历史单元测试的三参构造器。 */
    public AuthController(
            ObjectProvider<TokenRevocationStore> tokenRevocationStoreProvider,
            UserSecurityService userSecurityService,
            KickoffCommandService kickoffCommandService) {
        this(tokenRevocationStoreProvider, userSecurityService, kickoffCommandService, null);
    }

    /** 查询当前登录用户的所有在线终端设备（当前设备排在首位）。 */
    @GetMapping("/devices")
    public List<OnlineDeviceResponse> listOnlineDevices(SessionPrincipal session) {
        if (onlineRouteQueryService == null) {
            return List.of();
        }
        List<RouteSnapshot> routes = onlineRouteQueryService.findByUser(session.getUserId());
        if (routes == null || routes.isEmpty()) {
            return List.of();
        }
        String currentDeviceId = session.getDeviceId();
        Map<String, OnlineDeviceResponse> byDevice = new LinkedHashMap<>();
        for (RouteSnapshot route : routes) {
            if (route == null || route.getDeviceId() == null || route.getDeviceId().isBlank()) {
                continue;
            }
            String deviceId = route.getDeviceId().trim();
            long connectedAt = route.getConnectedAt() == null ? 0L : route.getConnectedAt();
            long lastActive = route.getHeartbeatAt() != null && route.getHeartbeatAt() > 0L
                    ? route.getHeartbeatAt()
                    : connectedAt;
            OnlineDeviceResponse existing = byDevice.get(deviceId);
            if (existing != null && existing.getLastActiveTime() >= lastActive) {
                continue;
            }
            PlatformType platform = PlatformType.fromCode(route.getPlatformId());
            OnlineDeviceResponse item = new OnlineDeviceResponse();
            item.setDeviceId(deviceId);
            item.setSessionId(route.getSessionId() == null ? "" : route.getSessionId());
            item.setPlatformId(platform.getCode());
            item.setPlatformName(platform.getDisplayName());
            item.setGatewayNode(route.getGatewayNode() == null ? "" : route.getGatewayNode());
            item.setConnectedAt(connectedAt);
            item.setLastActiveTime(lastActive);
            item.setCurrent(deviceId.equals(currentDeviceId));
            byDevice.put(deviceId, item);
        }
        List<OnlineDeviceResponse> result = new ArrayList<>(byDevice.values());
        result.sort(Comparator
                .comparing(OnlineDeviceResponse::isCurrent, Comparator.reverseOrder())
                .thenComparing(Comparator.comparingLong(OnlineDeviceResponse::getLastActiveTime).reversed())
                .thenComparing(OnlineDeviceResponse::getDeviceId));
        return result;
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
