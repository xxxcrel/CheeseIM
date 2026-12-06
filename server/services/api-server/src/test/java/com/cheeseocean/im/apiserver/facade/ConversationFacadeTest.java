package com.cheeseocean.im.apiserver.facade;

import com.cheeseocean.im.apiserver.model.request.ListConversationsRequest;
import com.cheeseocean.im.apiserver.model.response.ConversationIncrementalSyncResponse;
import com.cheeseocean.im.apiserver.model.response.ConversationResponse;
import com.cheeseocean.im.common.api.business.domain.User;
import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationControlEventQueryService;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.ConversationSyncService;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.dto.conversation.ConversationIncrementalSyncResult;
import com.cheeseocean.im.common.api.enums.SessionStatus;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.api.message.MessageMutationService;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.api.user.UserInfoService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConversationFacadeTest {

    @Test
    void listConversationsShouldTreatNullServiceResultAsEmptyList() {
        ConversationService conversationService = mock(ConversationService.class);
        when(conversationService.getAllConversations(anyString())).thenReturn(null);
        ConversationFacade facade = createFacade(conversationService, mock(UserInfoService.class));

        ListConversationsRequest request = new ListConversationsRequest();
        request.setLimit(20);

        List<?> responses = facade.listConversations(session("u100"), request);
        assertNotNull(responses);
        assertTrue(responses.isEmpty());
    }

    @Test
    void listConversationsShouldBatchFetchDirectPeerNicknamesOnce() {
        ConversationService conversationService = mock(ConversationService.class);
        UserInfoService userInfoService = mock(UserInfoService.class);
        UserConversation c1 = conversation("s:u100:u2", "u2");
        c1.setUpdatedAt(200L);
        UserConversation c2 = conversation("s:u100:u3", "u3");
        c2.setUpdatedAt(100L);
        when(conversationService.getAllConversations("u100")).thenReturn(List.of(c1, c2));

        User u2 = new User();
        u2.setUserId("u2");
        u2.setNickname("Alice");
        User u3 = new User();
        u3.setUserId("u3");
        u3.setNickname("Bob");
        when(userInfoService.getUsersInfo(List.of("u2", "u3"))).thenReturn(List.of(u2, u3));

        ConversationFacade facade = createFacade(conversationService, userInfoService);
        ListConversationsRequest request = new ListConversationsRequest();
        request.setLimit(20);

        List<ConversationResponse> responses = facade.listConversations(session("u100"), request);

        assertEquals(2, responses.size());
        assertEquals("Alice", responses.get(0).getTitle());
        assertEquals("Bob", responses.get(1).getTitle());
        verify(userInfoService).getUsersInfo(List.of("u2", "u3"));
        verify(userInfoService, never()).getUserInfo(anyString());
    }

    @Test
    void getAllConversationsShouldTreatNullServiceResultAsEmptyList() {
        ConversationService conversationService = mock(ConversationService.class);
        when(conversationService.getAllConversations(anyString())).thenReturn(null);
        ConversationFacade facade = createFacade(conversationService, mock(UserInfoService.class));

        List<?> responses = facade.getAllConversations(session("u100"));
        assertNotNull(responses);
        assertTrue(responses.isEmpty());
    }

    @Test
    void syncConversationsShouldMapIncrementalResult() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationIncrementalSyncResult syncResult = new ConversationIncrementalSyncResult();
        syncResult.setVersionId("v1");
        syncResult.setVersion(3);
        syncResult.setIdHash(99);
        syncResult.setFull(false);
        syncResult.setUpdate(List.of(conversation("c1", "u2")));
        syncResult.setDelete(List.of("c0"));
        when(conversationService.syncConversations("u100", "v1", 2, 88)).thenReturn(syncResult);

        ConversationFacade facade = createFacade(conversationService, mock(UserInfoService.class));

        ConversationIncrementalSyncResponse response = facade.syncConversations(session("u100"), "v1", 2L, 88L);

        assertEquals("v1", response.getVersionId());
        assertEquals(3, response.getVersion());
        assertEquals(99, response.getIdHash());
        assertEquals("c1", response.getUpdate().get(0).getConversationId());
        assertEquals(List.of("c0"), response.getDelete());
        verify(conversationService).syncConversations("u100", "v1", 2, 88);
    }

    @Test
    void deleteConversationShouldDeleteOnlyCurrentUsersConversation() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationFacade facade = createFacade(conversationService, mock(UserInfoService.class));

        facade.deleteConversation(session("u100"), "s:u100:u200");

        verify(conversationService).deleteConversation("u100", "s:u100:u200");
    }

    private static ConversationFacade createFacade(
            ConversationService conversationService,
            UserInfoService userInfoService) {
        return new ConversationFacade(
                conversationService,
                mock(ConversationSyncService.class),
                mock(ReadStateService.class),
                mock(MessageHistoryQueryService.class),
                mock(ConversationControlEventQueryService.class),
                userInfoService,
                mock(MessageMutationService.class));
    }

    private static SessionPrincipal session(String userId) {
        SessionPrincipal session = new SessionPrincipal();
        session.setUserId(userId);
        session.setStatus(SessionStatus.ACTIVE);
        return session;
    }

    private static UserConversation conversation(String conversationId, String targetId) {
        UserConversation conversation = new UserConversation();
        conversation.setOwnerUserId("u100");
        conversation.setConversationId(conversationId);
        conversation.setChatType(1);
        conversation.setTargetId(targetId);
        return conversation;
    }
}
