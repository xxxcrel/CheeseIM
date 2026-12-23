package com.cheeseocean.im.postdesk.controller;

import com.cheeseocean.im.postdesk.auth.AccessTokenSessionResolver;
import com.cheeseocean.im.postdesk.auth.CurrentPrincipalArgumentResolver;
import com.cheeseocean.im.postdesk.exception.ApiExceptionHandler;
import com.cheeseocean.im.postdesk.facade.GroupFacade;
import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.GroupMember;
import com.cheeseocean.im.common.api.business.domain.User;
import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.GroupMemberRoleEnum;
import com.cheeseocean.im.common.api.enums.GroupStatusEnum;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.enums.NeedVerificationEnum;
import com.cheeseocean.im.common.api.enums.SessionStatus;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.group.GroupMembershipCommandService;
import com.cheeseocean.im.common.api.group.GroupMembershipQueryService;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.api.user.UserInfoService;
import org.apache.dubbo.rpc.RpcException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * @author xxxcrel
 */
class GroupControllerTest {

    private ConversationService conversationService;
    private GroupMembershipQueryService groupMembershipQueryService;
    private GroupMembershipCommandService groupMembershipCommandService;
    private UserInfoService userInfoService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        conversationService = mock(ConversationService.class);
        groupMembershipQueryService = mock(GroupMembershipQueryService.class);
        groupMembershipCommandService = mock(GroupMembershipCommandService.class);
        userInfoService = mock(UserInfoService.class);
        GroupFacade groupFacade = new GroupFacade(
                groupMembershipQueryService, groupMembershipCommandService, userInfoService);
        GroupController controller = new GroupController(groupMembershipQueryService, conversationService, groupFacade);
        AccessTokenSessionResolver resolver = mock(AccessTokenSessionResolver.class);
        when(resolver.resolve("Bearer token")).thenReturn(session("userB"));
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ApiExceptionHandler())
                .setCustomArgumentResolvers(new CurrentPrincipalArgumentResolver(resolver))
                .build();
    }

    @Test
    void listShouldReturnCurrentUsersGroupsInSingleBatchRpc() throws Exception {
        when(conversationService.getAllConversations("userB"))
                .thenReturn(List.of(groupConversation("crew"), groupConversation("design")));
        when(groupMembershipQueryService.queryMemberGroups("userB", List.of("crew", "design")))
                .thenReturn(List.of(group("crew", "Crew")));

        mockMvc.perform(get("/api/im/groups")
                .header("Authorization", "Bearer token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].groupId").value("crew"))
                .andExpect(jsonPath("$[0].groupName").value("Crew"));

        verify(conversationService).getAllConversations("userB");
        verify(groupMembershipQueryService).queryMemberGroups("userB", List.of("crew", "design"));
        verifyNoMoreInteractions(groupMembershipQueryService);
    }

    @Test
    void listShouldExcludeDisbandedGroups() throws Exception {
        Group active = group("crew", "Crew");
        Group disbanded = group("old", "Old Group");
        disbanded.setStatus(GroupStatusEnum.DISBANDED);

        when(conversationService.getAllConversations("userB"))
                .thenReturn(List.of(groupConversation("crew"), groupConversation("old")));
        when(groupMembershipQueryService.queryMemberGroups("userB", List.of("crew", "old")))
                .thenReturn(List.of(active, disbanded));

        mockMvc.perform(get("/api/im/groups")
                .header("Authorization", "Bearer token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].groupId").value("crew"));
    }

    @Test
    void listShouldReturnErrorWhenConversationQueryFails() throws Exception {
        when(conversationService.getAllConversations("userB"))
                .thenThrow(new RpcException("conversation query unavailable"));

        mockMvc.perform(get("/api/im/groups")
                .header("Authorization", "Bearer token")
                .header("X-Request-Id", "req-grp-1"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$").isMap())
                .andExpect(jsonPath("$.code").value(ErrorCode.INTERNAL_ERROR.getCode()))
                .andExpect(jsonPath("$.message").value("Internal server error."))
                .andExpect(jsonPath("$.requestId").value("req-grp-1"));

        verify(conversationService).getAllConversations("userB");
        verifyNoInteractions(groupMembershipQueryService);
    }

    @Test
    void listShouldReturnErrorWhenBatchGroupQueryFails() throws Exception {
        when(conversationService.getAllConversations("userB"))
                .thenReturn(List.of(groupConversation("crew"), groupConversation("design")));
        when(groupMembershipQueryService.queryMemberGroups("userB", List.of("crew", "design")))
                .thenThrow(new RpcException("group query unavailable"));

        mockMvc.perform(get("/api/im/groups")
                .header("Authorization", "Bearer token"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$").isMap())
                .andExpect(jsonPath("$.code").value(ErrorCode.INTERNAL_ERROR.getCode()))
                .andExpect(jsonPath("$.message").value("Internal server error."))
                .andExpect(jsonPath("$.requestId").isNotEmpty());

        verify(groupMembershipQueryService).queryMemberGroups("userB", List.of("crew", "design"));
    }

    @Test
    void dismissShouldReturnForbiddenWhenNonOwnerCalls() throws Exception {
        doThrow(new BusinessException(ErrorCode.GROUP_PERMISSION_DENIED, "仅群主可解散群聊"))
                .when(groupMembershipCommandService).dismissGroup("crew", "userB");

        mockMvc.perform(post("/api/im/groups/crew/dismiss")
                        .header("Authorization", "Bearer token"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.GROUP_PERMISSION_DENIED.getCode()))
                .andExpect(jsonPath("$.message").value("You do not have permission to perform this group action."))
                .andExpect(jsonPath("$.requestId").isNotEmpty());
    }

    @Test
    void detailAndMembersShouldReturnRoleAndUserProfiles() throws Exception {
        Group g = group("crew", "Crew");
        g.setNotification("欢迎进群");
        GroupMember owner = new GroupMember();
        owner.setGroupId("crew");
        owner.setUserId("userA");
        owner.setRoleLevel(GroupMemberRoleEnum.OWNER);
        GroupMember self = new GroupMember();
        self.setGroupId("crew");
        self.setUserId("userB");
        self.setRoleLevel(GroupMemberRoleEnum.ADMIN);

        User ua = new User();
        ua.setUserId("userA");
        ua.setNickname("群主甲");
        ua.setAvatarUrl("media:med_a");
        User ub = new User();
        ub.setUserId("userB");
        ub.setNickname("管理乙");

        when(groupMembershipQueryService.queryGroup("crew")).thenReturn(g);
        when(groupMembershipQueryService.queryGroupMember("crew", "userB")).thenReturn(self);
        when(groupMembershipQueryService.isGroupMember("crew", "userB")).thenReturn(true);
        when(groupMembershipQueryService.queryGroupMemberDetails("crew")).thenReturn(List.of(owner, self));
        when(userInfoService.getUsersInfo(List.of("userA", "userB"))).thenReturn(List.of(ua, ub));

        mockMvc.perform(get("/api/im/groups/crew")
                        .header("Authorization", "Bearer token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.groupId").value("crew"))
                .andExpect(jsonPath("$.ownerUserId").value("userA"))
                .andExpect(jsonPath("$.myRoleLevel").value(GroupMemberRoleEnum.ADMIN.getCode()))
                .andExpect(jsonPath("$.notification").value("欢迎进群"))
                .andExpect(jsonPath("$.memberCount").value(2));

        mockMvc.perform(get("/api/im/groups/crew/members")
                        .header("Authorization", "Bearer token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].userId").value("userA"))
                .andExpect(jsonPath("$[0].displayName").value("群主甲"))
                .andExpect(jsonPath("$[0].avatarUrl").value("media:med_a"))
                .andExpect(jsonPath("$[0].roleLevel").value(GroupMemberRoleEnum.OWNER.getCode()));
    }

    private static SessionPrincipal session(String userId) {
        SessionPrincipal session = new SessionPrincipal();
        session.setUserId(userId);
        session.setTenantId("tenant_01");
        session.setSessionId("sess_01");
        session.setDeviceId("dev_01");
        session.setStatus(SessionStatus.ACTIVE);
        return session;
    }

    private static UserConversation groupConversation(String groupId) {
        UserConversation conversation = new UserConversation();
        conversation.setConversationId("g:" + groupId);
        conversation.setTargetId(groupId);
        conversation.setChatType(ChatType.GROUP.getCode());
        return conversation;
    }

    private static Group group(String groupId, String name) {
        Group group = new Group();
        group.setGroupId(groupId);
        group.setGroupName(name);
        group.setAvatarUrl("https://cdn.example.com/" + groupId + ".png");
        group.setStatus(GroupStatusEnum.NORMAL);
        group.setGroupType(GroupTypeEnum.NORMAL_GROUP);
        group.setNeedVerification(NeedVerificationEnum.REQUIRED);
        return group;
    }
}
