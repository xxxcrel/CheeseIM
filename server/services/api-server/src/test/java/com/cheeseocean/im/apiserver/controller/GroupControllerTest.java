package com.cheeseocean.im.apiserver.controller;

import com.cheeseocean.im.apiserver.auth.AccessTokenSessionResolver;
import com.cheeseocean.im.apiserver.auth.CurrentPrincipalArgumentResolver;
import com.cheeseocean.im.apiserver.exception.ApiExceptionHandler;
import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.enums.GroupStatusEnum;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.enums.NeedVerificationEnum;
import com.cheeseocean.im.common.api.enums.SessionStatus;
import com.cheeseocean.im.common.api.group.GroupMembershipQueryService;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import org.apache.dubbo.rpc.RpcException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * @author xxxcrel
 */
class GroupControllerTest {

    private ConversationService conversationService;
    private GroupMembershipQueryService groupMembershipQueryService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        conversationService = mock(ConversationService.class);
        groupMembershipQueryService = mock(GroupMembershipQueryService.class);
        GroupController controller = new GroupController(groupMembershipQueryService, conversationService);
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
                .header("Authorization", "Bearer token"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$").isMap())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value("RUNTIME_ERROR"))
                .andExpect(jsonPath("$.path").value("/api/im/groups"));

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
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value("RUNTIME_ERROR"))
                .andExpect(jsonPath("$.path").value("/api/im/groups"));

        verify(groupMembershipQueryService).queryMemberGroups("userB", List.of("crew", "design"));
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
