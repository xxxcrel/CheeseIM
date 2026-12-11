package com.cheeseocean.im.apiserver.controller;

import com.cheeseocean.im.apiserver.exception.ApiExceptionHandler;
import com.cheeseocean.im.apiserver.model.request.KickoffDeviceRequest;
import com.cheeseocean.im.apiserver.model.request.LogoutRequest;
import com.cheeseocean.im.common.api.connection.KickoffCommandService;
import com.cheeseocean.im.common.api.dto.user.KickoffCommand;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.api.session.UserSecurityState;
import com.cheeseocean.im.common.api.user.UserSecurityService;
import com.cheeseocean.im.common.core.store.auth.TokenRevocationStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * @author xxxcrel
 */
class AuthControllerTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private TokenRevocationStore revocationStore;
    private UserSecurityService userSecurityService;
    private KickoffCommandService kickoffCommandService;
    private MockMvc mockMvc;
    private SessionPrincipal principal;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        revocationStore = mock(TokenRevocationStore.class);
        userSecurityService = mock(UserSecurityService.class);
        kickoffCommandService = mock(KickoffCommandService.class);
        ObjectProvider<TokenRevocationStore> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(revocationStore);

        principal = new SessionPrincipal();
        principal.setUserId("u100");
        principal.setSessionId("jti-1");
        AuthController controller = new AuthController(provider, userSecurityService, kickoffCommandService);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ApiExceptionHandler())
                .setCustomArgumentResolvers(new FixedPrincipalArgumentResolver(principal))
                .build();
    }

    @Test
    void logoutShouldRevokeJtiAndKickSession() throws Exception {
        LogoutRequest request = new LogoutRequest();
        request.setSessionId("jti-1");

        mockMvc.perform(post("/api/auth/logout")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        verify(revocationStore).revokeJti(eq("u100"), eq("jti-1"), anyLong());
        verify(kickoffCommandService).kickoffBySession(any(KickoffCommand.class));
    }

    @Test
    void kickoffDeviceShouldRevokeDeviceWatermarkAndKickDevice() throws Exception {
        KickoffDeviceRequest request = new KickoffDeviceRequest();
        request.setUserId("u100");

        mockMvc.perform(post("/api/auth/devices/dev-1/kickoff")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        verify(revocationStore).revokeDeviceBefore(eq("u100"), eq("dev-1"), anyLong());
        verify(kickoffCommandService).kickoffByDevice(any(KickoffCommand.class));
    }

    @Test
    void kickoffAllShouldAdvanceUserWatermarkAndKickAllDevices() throws Exception {
        UserSecurityState state = new UserSecurityState();
        state.setUserId("u100");
        state.setRevokedBeforeMs(1700000000000L);
        when(userSecurityService.revokeAllBefore(eq("u100"), anyLong())).thenReturn(state);

        mockMvc.perform(post("/api/auth/kickoff-all/u100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        verify(userSecurityService).revokeAllBefore(eq("u100"), anyLong());
        verify(revocationStore).revokeAllBefore("u100", 1700000000000L);
        verify(kickoffCommandService).kickoffByUser(any(KickoffCommand.class));
    }

    @Test
    void kickoffAllForAnotherUserShouldReturnForbidden() throws Exception {
        mockMvc.perform(post("/api/auth/kickoff-all/u200"))
                .andExpect(status().isForbidden());
    }

    private static final class FixedPrincipalArgumentResolver implements HandlerMethodArgumentResolver {
        private final SessionPrincipal principal;

        private FixedPrincipalArgumentResolver(SessionPrincipal principal) {
            this.principal = principal;
        }

        @Override
        public boolean supportsParameter(@NonNull MethodParameter parameter) {
            return SessionPrincipal.class.isAssignableFrom(parameter.getParameterType());
        }

        @Override
        public @Nullable Object resolveArgument(
                @NonNull MethodParameter parameter,
                @Nullable ModelAndViewContainer mavContainer,
                @NonNull NativeWebRequest webRequest,
                @Nullable WebDataBinderFactory binderFactory) {
            return principal;
        }
    }
}
