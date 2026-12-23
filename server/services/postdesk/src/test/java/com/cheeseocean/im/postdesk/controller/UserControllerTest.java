package com.cheeseocean.im.postdesk.controller;

import com.cheeseocean.im.postdesk.auth.AccessTokenSessionResolver;
import com.cheeseocean.im.postdesk.auth.CurrentPrincipalArgumentResolver;
import com.cheeseocean.im.postdesk.exception.ApiExceptionHandler;
import com.cheeseocean.im.postdesk.facade.UserFacade;
import com.cheeseocean.im.postdesk.model.response.UserSettingsResponse;
import com.cheeseocean.im.common.api.business.domain.User;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.api.enums.SessionStatus;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.api.user.UserInfoService;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * @author xxxcrel
 */
class UserControllerTest {

    @Test
    void getShouldReturnCurrentSettings() throws Exception {
        UserFacade userFacade = mock(UserFacade.class);
        UserSettingsResponse response = new UserSettingsResponse();
        response.setReceiveOpt(2);
        when(userFacade.getUserSettings(any(SessionPrincipal.class))).thenReturn(response);

        AccessTokenSessionResolver resolver = mock(AccessTokenSessionResolver.class);
        when(resolver.resolve("Bearer token")).thenReturn(session("u100"));

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new UserController(userFacade))
                .setCustomArgumentResolvers(new CurrentPrincipalArgumentResolver(resolver))
                .build();

        mockMvc.perform(get("/api/im/user/settings").header("Authorization", "Bearer token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.receiveOpt").value(2));
    }

    @Test
    void putShouldPersistValidReceiveOptionAndReturnNoContent() throws Exception {
        UserInfoService userInfoService = mock(UserInfoService.class);
        when(userInfoService.getReceiveOptions("u100")).thenReturn(ReceiveOption.DO_NOT_DISTURB.getCode());
        UserFacade userFacade = new UserFacade(userInfoService);

        AccessTokenSessionResolver resolver = mock(AccessTokenSessionResolver.class);
        when(resolver.resolve("Bearer token")).thenReturn(session("u100"));

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new UserController(userFacade))
                .setControllerAdvice(new ApiExceptionHandler())
                .setCustomArgumentResolvers(new CurrentPrincipalArgumentResolver(resolver))
                .build();

        mockMvc.perform(put("/api/im/user/settings")
                        .header("Authorization", "Bearer token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"receiveOpt\":2}"))
                .andExpect(status().isNoContent());

        verify(userInfoService).updateReceiveOptions("u100", ReceiveOption.DO_NOT_DISTURB.getCode());

        mockMvc.perform(get("/api/im/user/settings").header("Authorization", "Bearer token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.receiveOpt").value(2));
    }

    @Test
    void putShouldRejectInvalidOrMissingReceiveOptionWithBadRequest() throws Exception {
        UserInfoService userInfoService = mock(UserInfoService.class);
        UserFacade userFacade = new UserFacade(userInfoService);

        AccessTokenSessionResolver resolver = mock(AccessTokenSessionResolver.class);
        when(resolver.resolve("Bearer token")).thenReturn(session("u100"));

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new UserController(userFacade))
                .setControllerAdvice(new ApiExceptionHandler())
                .setCustomArgumentResolvers(new CurrentPrincipalArgumentResolver(resolver))
                .build();

        mockMvc.perform(put("/api/im/user/settings")
                        .header("Authorization", "Bearer token")
                        .header("X-Request-Id", "req-user-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"receiveOpt\":99}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(ErrorCode.INVALID_PARAM.getCode()))
                .andExpect(jsonPath("$.message").value("Invalid request parameters."))
                .andExpect(jsonPath("$.requestId").value("req-user-1"));

        mockMvc.perform(put("/api/im/user/settings")
                        .header("Authorization", "Bearer token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(ErrorCode.INVALID_PARAM.getCode()))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("receiveOpt"))
                .andExpect(jsonPath("$.fieldErrors[0].code").value("REQUIRED"));

        verify(userInfoService, never()).updateReceiveOptions(anyString(), anyInt());
    }

    @Test
    void profileAndBatchProfilesShouldReturnNicknames() throws Exception {
        UserInfoService userInfoService = mock(UserInfoService.class);
        User self = new User();
        self.setUserId("u100");
        self.setNickname("阿明");
        User peer = new User();
        peer.setUserId("u200");
        peer.setNickname("小红");
        when(userInfoService.getUserInfo("u100")).thenReturn(self);
        when(userInfoService.getUsersInfo(List.of("u100", "u200"))).thenReturn(List.of(self, peer));

        UserFacade userFacade = new UserFacade(userInfoService);
        AccessTokenSessionResolver resolver = mock(AccessTokenSessionResolver.class);
        when(resolver.resolve("Bearer token")).thenReturn(session("u100"));

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new UserController(userFacade))
                .setCustomArgumentResolvers(new CurrentPrincipalArgumentResolver(resolver))
                .build();

        mockMvc.perform(get("/api/im/user/profile").header("Authorization", "Bearer token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value("u100"))
                .andExpect(jsonPath("$.nickname").value("阿明"));

        mockMvc.perform(post("/api/im/user/profiles")
                        .header("Authorization", "Bearer token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userIds\":[\"u100\",\"u200\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].nickname").value("阿明"))
                .andExpect(jsonPath("$[1].nickname").value("小红"));
    }

    @Test
    void putProfileShouldUpdateNicknameAndAvatarUrl() throws Exception {
        UserInfoService userInfoService = mock(UserInfoService.class);
        User updated = new User();
        updated.setUserId("u100");
        updated.setNickname("新昵称");
        updated.setAvatarUrl("media:med_avatar_1");
        when(userInfoService.getUserInfo("u100")).thenReturn(updated);

        UserFacade userFacade = new UserFacade(userInfoService);
        AccessTokenSessionResolver resolver = mock(AccessTokenSessionResolver.class);
        when(resolver.resolve("Bearer token")).thenReturn(session("u100"));

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new UserController(userFacade))
                .setControllerAdvice(new ApiExceptionHandler())
                .setCustomArgumentResolvers(new CurrentPrincipalArgumentResolver(resolver))
                .build();

        mockMvc.perform(put("/api/im/user/profile")
                        .header("Authorization", "Bearer token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nickname\":\"新昵称\",\"avatarUrl\":\"media:med_avatar_1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value("u100"))
                .andExpect(jsonPath("$.nickname").value("新昵称"))
                .andExpect(jsonPath("$.avatarUrl").value("media:med_avatar_1"));

        verify(userInfoService).updateUserInfo(anyString(), any());
    }

    private static SessionPrincipal session(String userId) {
        SessionPrincipal session = new SessionPrincipal();
        session.setUserId(userId);
        session.setStatus(SessionStatus.ACTIVE);
        return session;
    }
}
