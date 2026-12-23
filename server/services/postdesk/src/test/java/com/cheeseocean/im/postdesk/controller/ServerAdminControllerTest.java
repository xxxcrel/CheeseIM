package com.cheeseocean.im.postdesk.controller;

import com.cheeseocean.im.postdesk.exception.ApiExceptionHandler;
import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.User;
import com.cheeseocean.im.common.api.connection.KickoffCommandService;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dto.message.SendMessageReq;
import com.cheeseocean.im.common.api.dto.message.SendMessageResp;
import com.cheeseocean.im.common.api.dto.user.KickoffCommand;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.group.GroupMembershipCommandService;
import com.cheeseocean.im.common.api.message.MessageSender;
import com.cheeseocean.im.common.api.session.UserSecurityState;
import com.cheeseocean.im.common.api.user.UserInfoService;
import com.cheeseocean.im.common.api.user.UserSecurityService;
import com.cheeseocean.im.common.core.auth.ImTokenProperties;
import com.cheeseocean.im.common.core.auth.ImTokenService;
import com.cheeseocean.im.common.core.store.auth.TokenRevocationStore;
import com.cheeseocean.im.postdesk.facade.GroupFacade;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Field;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * @author xxxcrel
 */
class ServerAdminControllerTest {

    private ImTokenService tokenService;
    private TokenRevocationStore revocationStore;
    private UserInfoService userInfoService;
    private UserSecurityService userSecurityService;
    private GroupMembershipCommandService groupCommandService;
    private MessageSender messageSender;
    private KickoffCommandService kickoffCommandService;
    private MockMvc mockMvc;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ImTokenProperties tokenProps = new ImTokenProperties();
        tokenProps.setSecret("server-admin-test-token-secret-at-least-32-chars!");
        tokenService = new ImTokenService(tokenProps);
        revocationStore = mock(TokenRevocationStore.class);
        userInfoService = mock(UserInfoService.class);
        userSecurityService = mock(UserSecurityService.class);
        groupCommandService = mock(GroupMembershipCommandService.class);
        messageSender = mock(MessageSender.class);
        kickoffCommandService = mock(KickoffCommandService.class);
        ObjectProvider<TokenRevocationStore> revProvider = mock(ObjectProvider.class);
        when(revProvider.getIfAvailable()).thenReturn(revocationStore);

        ServerAdminController controller = new ServerAdminController(
                tokenService, revProvider, userInfoService, userSecurityService,
                groupCommandService, messageSender, kickoffCommandService);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    @Test
    void issueTokenShouldReturnVerifiableImToken() throws Exception {
        User existing = new User();
        existing.setUserId("u100");
        existing.setNickname("自定义昵称");
        when(userInfoService.getUserInfo("u100")).thenReturn(existing);

        mockMvc.perform(post("/api/server/tokens")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"userId":"u100","deviceId":"ios-1","platformId":1,"ttlSeconds":3600}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").isNotEmpty())
                .andExpect(jsonPath("$.userId").value("u100"))
                .andExpect(jsonPath("$.nickname").value("自定义昵称"))
                .andExpect(jsonPath("$.deviceId").value("ios-1"));
    }

    @Test
    void syncUsersWithCreateOnlyShouldNotOverwriteExistingNickname() throws Exception {
        when(userInfoService.filterExistingUserIds(List.of("u100"))).thenReturn(List.of("u100"));

        mockMvc.perform(post("/api/server/users/sync")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                [{"userId":"u100","nickname":"用户8001","createOnly":true}]
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.updated").value(0));

        verify(userInfoService, never()).updateUserInfo(eq("u100"), any());
    }

    @Test
    void banUserShouldPersistRevokeAndKickoff() throws Exception {
        UserSecurityState state = new UserSecurityState();
        state.setUserId("u100");
        state.setBanned(true);
        state.setRevokedBeforeMs(1700000000000L);
        when(userSecurityService.setBanned("u100", true)).thenReturn(state);

        mockMvc.perform(post("/api/server/users/u100/ban"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.banned").value(true));

        verify(revocationStore).setBanned("u100", true, 1700000000000L);
        verify(kickoffCommandService).kickoffByUser(any(KickoffCommand.class));
    }

    @Test
    void createGroupAndSendServerMessageShouldDelegateToServices() throws Exception {
        Group created = new Group();
        created.setGroupId("g_order_1");
        created.setGroupName("订单客服群");
        created.setMembershipVersion(1L);
        when(groupCommandService.createGroup(any(Group.class), anyList())).thenReturn(created);

        mockMvc.perform(post("/api/server/groups")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"groupId":"g_order_1","groupName":"订单客服群","creatorUserId":"u1","memberUserIds":["u1","u2"]}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.groupId").value("g_order_1"));

        verify(groupCommandService).createGroup(any(Group.class), anyList());

        SendMessageResp resp = new SendMessageResp();
        resp.setServerMsgId("srv-1");
        when(messageSender.sendMessage(any(SendMessageReq.class))).thenReturn(resp);

        mockMvc.perform(post("/api/server/messages/send")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"senderId":"sys_bot","receiverId":"u2","content":"您的订单已发货"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.serverMsgId").value("srv-1"));
    }

    @Test
    void createSuperGroupShouldNotDependOnConversationServiceOrTriggerViewDiffusion() throws Exception {
        Group created = new Group();
        created.setGroupId("sg_live_1");
        created.setGroupName("万人直播超级群");
        created.setGroupType(GroupTypeEnum.SUPER_GROUP);
        created.setMembershipVersion(1L);
        when(groupCommandService.createGroup(any(Group.class), anyList())).thenReturn(created);

        mockMvc.perform(post("/api/server/groups")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"groupId":"sg_live_1","groupName":"万人直播超级群","creatorUserId":"u1","memberUserIds":["u1","u2","u3"],"groupType":3}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.groupId").value("sg_live_1"));

        ArgumentCaptor<Group> groupCaptor = ArgumentCaptor.forClass(Group.class);
        verify(groupCommandService).createGroup(groupCaptor.capture(), anyList());
        assertEquals(GroupTypeEnum.SUPER_GROUP, groupCaptor.getValue().getGroupType());

        for (Field field : ServerAdminController.class.getDeclaredFields()) {
            assertFalse(ConversationService.class.isAssignableFrom(field.getType()),
                    "ServerAdminController 不得保留 ConversationService 二段建群会话依赖");
        }
        for (Field field : GroupFacade.class.getDeclaredFields()) {
            assertFalse(ConversationService.class.isAssignableFrom(field.getType()),
                    "GroupFacade 不得保留跨 RPC 二段建群会话依赖");
        }
    }
}
