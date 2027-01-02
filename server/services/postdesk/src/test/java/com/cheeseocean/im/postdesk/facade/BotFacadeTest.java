package com.cheeseocean.im.postdesk.facade;

import com.cheeseocean.im.common.api.business.domain.User;
import com.cheeseocean.im.common.api.connection.KickoffCommandService;
import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.dto.user.RegisterUserRequest;
import com.cheeseocean.im.common.api.dto.user.UpdateUserInfoRequest;
import com.cheeseocean.im.common.api.route.OnlineRouteQueryService;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.api.session.UserSecurityState;
import com.cheeseocean.im.common.api.user.UserInfoService;
import com.cheeseocean.im.common.api.user.UserSecurityService;
import com.cheeseocean.im.common.core.auth.ImTokenService;
import com.cheeseocean.im.common.core.store.auth.TokenRevocationStore;
import com.cheeseocean.im.common.core.util.ObjectMapperFactory;
import com.cheeseocean.im.postdesk.exception.ApiAuthorizationException;
import com.cheeseocean.im.postdesk.model.request.CreateBotRequest;
import com.cheeseocean.im.postdesk.model.request.UpdateBotRequest;
import com.cheeseocean.im.postdesk.model.response.BotResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BotFacadeTest {

    private UserInfoService userInfoService;
    private UserSecurityService userSecurityService;
    private KickoffCommandService kickoffCommandService;
    private OnlineRouteQueryService onlineRouteQueryService;
    private ImTokenService imTokenService;
    private TokenRevocationStore tokenRevocationStore;
    private Map<String, User> users;
    private BotFacade botFacade;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        users = new ConcurrentHashMap<>();
        userInfoService = mock(UserInfoService.class);
        userSecurityService = mock(UserSecurityService.class);
        kickoffCommandService = mock(KickoffCommandService.class);
        onlineRouteQueryService = mock(OnlineRouteQueryService.class);
        imTokenService = mock(ImTokenService.class);
        tokenRevocationStore = mock(TokenRevocationStore.class);

        doAnswer(inv -> {
            List<RegisterUserRequest> reqs = inv.getArgument(0);
            for (RegisterUserRequest r : reqs) {
                User u = new User();
                u.setUserId(r.getUserId());
                u.setNickname(r.getNickname());
                u.setAvatarUrl(r.getFaceUrl());
                u.setEx(r.getEx());
                u.setCreateTime(System.currentTimeMillis());
                users.put(u.getUserId(), u);
            }
            return null;
        }).when(userInfoService).registerUsers(any());

        doAnswer(inv -> {
            String uid = inv.getArgument(0);
            UpdateUserInfoRequest patch = inv.getArgument(1);
            User u = users.get(uid);
            if (u != null) {
                if (patch.getNickname() != null) u.setNickname(patch.getNickname());
                if (patch.getEx() != null) u.setEx(patch.getEx());
            }
            return null;
        }).when(userInfoService).updateUserInfo(anyString(), any());

        when(userInfoService.getUserInfo(anyString())).thenAnswer(inv -> users.get(inv.getArgument(0)));
        when(userInfoService.pageQueryUsers(anyInt(), anyInt(), anyString())).thenAnswer(inv -> {
            String kw = inv.getArgument(2);
            List<User> out = new ArrayList<>();
            for (User u : users.values()) {
                if (u.getUserId().contains(kw)) {
                    out.add(u);
                }
            }
            return out;
        });

        when(imTokenService.issue(anyString(), anyString(), anyInt(), anyLong()))
                .thenAnswer(inv -> new ImTokenService.IssuedToken(
                        "tok_" + inv.getArgument(0),
                        "jti_1",
                        1000L,
                        9000L));
        when(userSecurityService.revokeAllBefore(anyString(), anyLong()))
                .thenAnswer(inv -> {
                    UserSecurityState st = new UserSecurityState();
                    st.setUserId(inv.getArgument(0));
                    st.setBanned(false);
                    st.setRevokedBeforeMs(inv.getArgument(1));
                    return st;
                });
        when(userSecurityService.setBanned(anyString(), eq(true)))
                .thenAnswer(inv -> {
                    UserSecurityState st = new UserSecurityState();
                    st.setUserId(inv.getArgument(0));
                    st.setBanned(true);
                    st.setRevokedBeforeMs(2000L);
                    return st;
                });

        ObjectProvider<OnlineRouteQueryService> routeProvider = mock(ObjectProvider.class);
        when(routeProvider.getIfAvailable()).thenReturn(onlineRouteQueryService);
        ObjectProvider<TokenRevocationStore> revProvider = mock(ObjectProvider.class);
        when(revProvider.getIfAvailable()).thenReturn(tokenRevocationStore);

        botFacade = new BotFacade(
                userInfoService,
                userSecurityService,
                kickoffCommandService,
                routeProvider,
                imTokenService,
                revProvider,
                ObjectMapperFactory.createDefaultMapper());
    }

    @Test
    void createListUpdateRotateAndDeleteBotEnforcingOwnership() {
        SessionPrincipal owner = new SessionPrincipal();
        owner.setUserId("u_alice");
        owner.setDeviceId("d1");
        SessionPrincipal stranger = new SessionPrincipal();
        stranger.setUserId("u_bob");
        stranger.setDeviceId("d2");

        CreateBotRequest createReq = new CreateBotRequest();
        createReq.setDisplayName("My Claude Agent");
        createReq.setIconPreset("claude");

        BotResponse created = botFacade.createBot(owner, createReq);
        assertTrue(created.getBotUserId().startsWith("bot_"));
        assertEquals("My Claude Agent", created.getDisplayName());
        assertEquals("claude", created.getIconPreset());
        assertEquals("active", created.getStatus());
        assertNotNull(created.getToken());

        // List shows online status and hides token.
        RouteSnapshot route = new RouteSnapshot();
        route.setDeviceId("bot-" + created.getBotUserId());
        when(onlineRouteQueryService.findByUser(created.getBotUserId())).thenReturn(List.of(route));

        List<BotResponse> listed = botFacade.listMyBots(owner);
        assertEquals(1, listed.size());
        assertTrue(listed.get(0).isOnline());
        assertNull(listed.get(0).getToken());
        assertTrue(botFacade.listMyBots(stranger).isEmpty());

        // Stranger cannot update, rotate, or delete owner's bot.
        UpdateBotRequest patch = new UpdateBotRequest();
        patch.setStatus("paused");
        assertThrows(ApiAuthorizationException.class,
                () -> botFacade.updateBot(stranger, created.getBotUserId(), patch));
        assertThrows(ApiAuthorizationException.class,
                () -> botFacade.rotateBotToken(stranger, created.getBotUserId(), null));
        assertThrows(ApiAuthorizationException.class,
                () -> botFacade.deleteBot(stranger, created.getBotUserId()));

        // Owner updates status to paused.
        BotResponse updated = botFacade.updateBot(owner, created.getBotUserId(), patch);
        assertEquals("paused", updated.getStatus());

        // Owner rotates token -> revokes old + kicks + issues new token.
        BotResponse rotated = botFacade.rotateBotToken(owner, created.getBotUserId(), 3600L);
        assertNotNull(rotated.getToken());
        verify(tokenRevocationStore).revokeAllBefore(eq(created.getBotUserId()), anyLong());
        verify(kickoffCommandService).kickoffByUser(any());

        // Owner deletes bot -> banned & hidden from list.
        botFacade.deleteBot(owner, created.getBotUserId());
        verify(userSecurityService).setBanned(eq(created.getBotUserId()), eq(true));
        assertFalse(botFacade.listMyBots(owner).stream()
                .anyMatch(b -> b.getBotUserId().equals(created.getBotUserId())));
    }
}
