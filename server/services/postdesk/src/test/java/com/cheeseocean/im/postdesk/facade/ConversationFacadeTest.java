package com.cheeseocean.im.postdesk.facade;

import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.User;
import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.ConversationSyncService;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.dto.conversation.ConversationIncrementalSyncResult;
import com.cheeseocean.im.common.api.dto.conversation.ConversationReadSnapshot;
import com.cheeseocean.im.common.api.dto.conversation.PullMessages;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.PendingSendStatusItem;
import com.cheeseocean.im.common.api.enums.SessionStatus;
import com.cheeseocean.im.common.api.group.GroupMembershipQueryService;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.api.message.MessageMutationService;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.api.user.UserInfoService;
import com.cheeseocean.im.postdesk.model.request.ListConversationsRequest;
import com.cheeseocean.im.postdesk.model.request.PendingSendStatusRequest;
import com.cheeseocean.im.postdesk.model.request.PullMessagesRequest;
import com.cheeseocean.im.postdesk.model.request.SeqRangeItemRequest;
import com.cheeseocean.im.postdesk.model.response.ConversationIncrementalSyncResponse;
import com.cheeseocean.im.postdesk.model.response.ConversationReadSnapshotResponse;
import com.cheeseocean.im.postdesk.model.response.ConversationResponse;
import com.cheeseocean.im.postdesk.model.response.PendingSendStatusResponse;
import com.cheeseocean.im.postdesk.model.response.PullMessagesResponse;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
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

    @Test
    void listConversationsShouldBatchFetchGroupNames() {
        ConversationService conversationService = mock(ConversationService.class);
        GroupMembershipQueryService groupQueryService = mock(GroupMembershipQueryService.class);
        UserConversation groupConv = new UserConversation();
        groupConv.setOwnerUserId("u100");
        groupConv.setConversationId("g:g_arch");
        groupConv.setChatType(2);
        groupConv.setTargetId("g_arch");
        when(conversationService.getAllConversations("u100")).thenReturn(List.of(groupConv));

        Group group = new Group();
        group.setGroupId("g_arch");
        group.setGroupName("架构评审群");
        when(groupQueryService.queryMemberGroups("u100", List.of("g_arch"))).thenReturn(List.of(group));

        ConversationFacade facade = new ConversationFacade(
                conversationService,
                mock(ConversationSyncService.class),
                mock(ReadStateService.class),
                mock(MessageHistoryQueryService.class),
                mock(UserInfoService.class),
                groupQueryService,
                mock(MessageMutationService.class));

        ListConversationsRequest request = new ListConversationsRequest();
        request.setLimit(20);
        List<ConversationResponse> responses = facade.listConversations(session("u100"), request);

        assertEquals(1, responses.size());
        assertEquals("架构评审群", responses.get(0).getTitle());
        verify(groupQueryService).queryMemberGroups("u100", List.of("g_arch"));
    }

    @Test
    void pullMessagesShouldBackfillSenderNicknamesFromUserInfoService() {
        ConversationSyncService syncService = mock(ConversationSyncService.class);
        UserInfoService userInfoService = mock(UserInfoService.class);

        Message msg = new Message();
        msg.setSeq(1L);
        msg.setServerMsgId("sm-1");
        msg.setSenderId("u300");
        msg.setSenderNickName(null);

        PullMessages pulled = new PullMessages();
        pulled.setMessagesByConversation(Map.of("g:g_arch", List.of(msg)));
        pulled.setEndSeqByConversation(Map.of("g:g_arch", 1L));
        pulled.setCompletedByConversation(Map.of("g:g_arch", true));
        when(syncService.pullMessagesBySeqRanges(ArgumentMatchers.eq("u100"), ArgumentMatchers.anyList(), ArgumentMatchers.eq(40)))
                .thenReturn(pulled);

        User u300 = new User();
        u300.setUserId("u300");
        u300.setNickname("小王");
        when(userInfoService.getUsersInfo(List.of("u300"))).thenReturn(List.of(u300));

        ConversationFacade facade = new ConversationFacade(
                mock(ConversationService.class),
                syncService,
                mock(ReadStateService.class),
                mock(MessageHistoryQueryService.class),
                userInfoService,
                mock(GroupMembershipQueryService.class),
                mock(MessageMutationService.class));

        PullMessagesRequest req = new PullMessagesRequest();
        req.setLimitPerConversation(40);
        SeqRangeItemRequest range = new SeqRangeItemRequest();
        range.setConversationId("g:g_arch");
        range.setBeginSeq(1L);
        range.setEndSeq(40L);
        req.setRanges(List.of(range));

        PullMessagesResponse response = facade.pullMessages(session("u100"), req);
        assertEquals(1, response.getConversations().size());
        assertEquals("小王", response.getConversations().get(0).getMessages().get(0).getSenderNickName());
    }

    @Test
    void getConversationReadSnapshotsShouldMapPeerReadSeq() {
        ConversationSyncService syncService = mock(ConversationSyncService.class);
        ConversationReadSnapshot snap = new ConversationReadSnapshot();
        snap.setConversationId("s:u100:u200");
        snap.setReadSeq(5L);
        snap.setMaxSeq(12L);
        snap.setUnreadCount(3L);
        snap.setPeerDeliveredSeq(11L);
        snap.setPeerReadSeq(9L);
        when(syncService.getConversationReadSnapshots("u100", List.of("s:u100:u200")))
                .thenReturn(Map.of("s:u100:u200", snap));

        ConversationFacade facade = new ConversationFacade(
                mock(ConversationService.class),
                syncService,
                mock(ReadStateService.class),
                mock(MessageHistoryQueryService.class),
                mock(UserInfoService.class),
                mock(GroupMembershipQueryService.class),
                mock(MessageMutationService.class));

        List<ConversationReadSnapshotResponse> responses =
                facade.getConversationReadSnapshots(session("u100"), List.of("s:u100:u200"));
        assertEquals(1, responses.size());
        assertEquals(11L, responses.get(0).getPeerDeliveredSeq());
        assertEquals(9L, responses.get(0).getPeerReadSeq());
    }

    @Test
    void checkPendingSendStatusShouldDelegateToHistoryQueryService() {
        MessageHistoryQueryService historyQueryService = mock(MessageHistoryQueryService.class);
        PendingSendStatusItem item = new PendingSendStatusItem();
        item.setClientMsgId("c-1");
        item.setStatus("COMMITTED");
        item.setServerMsgId("s-1");
        item.setSeq(42L);
        when(historyQueryService.checkPendingSendStatus("u100", "g:crew", List.of("c-1")))
                .thenReturn(List.of(item));

        ConversationFacade facade = new ConversationFacade(
                mock(ConversationService.class),
                mock(ConversationSyncService.class),
                mock(ReadStateService.class),
                historyQueryService,
                mock(UserInfoService.class),
                mock(GroupMembershipQueryService.class),
                mock(MessageMutationService.class));

        PendingSendStatusRequest request = new PendingSendStatusRequest();
        request.setClientMsgIds(List.of("c-1"));

        PendingSendStatusResponse response = facade.checkPendingSendStatus(session("u100"), "g:crew", request);
        assertEquals("g:crew", response.getConversationId());
        assertEquals(1, response.getItems().size());
        assertEquals("COMMITTED", response.getItems().get(0).getStatus());
        assertEquals(42L, response.getItems().get(0).getSeq());
        verify(historyQueryService).checkPendingSendStatus("u100", "g:crew", List.of("c-1"));
    }

    @Test
    void checkPendingSendStatusShouldScopeLookupToAuthenticatedSessionUser() {
        MessageHistoryQueryService historyQueryService = mock(MessageHistoryQueryService.class);
        PendingSendStatusItem pendingItem = PendingSendStatusItem.pending("c-1");
        when(historyQueryService.checkPendingSendStatus("u200", "g:crew", List.of("c-1")))
                .thenReturn(List.of(pendingItem));

        ConversationFacade facade = new ConversationFacade(
                mock(ConversationService.class),
                mock(ConversationSyncService.class),
                mock(ReadStateService.class),
                historyQueryService,
                mock(UserInfoService.class),
                mock(GroupMembershipQueryService.class),
                mock(MessageMutationService.class));

        PendingSendStatusRequest request = new PendingSendStatusRequest();
        request.setClientMsgIds(List.of("c-1"));

        PendingSendStatusResponse response = facade.checkPendingSendStatus(session("u200"), "g:crew", request);
        assertEquals("PENDING", response.getItems().get(0).getStatus());
        verify(historyQueryService).checkPendingSendStatus("u200", "g:crew", List.of("c-1"));
        verify(historyQueryService, never()).checkPendingSendStatus("u100", "g:crew", List.of("c-1"));
    }

    private static ConversationFacade createFacade(
            ConversationService conversationService,
            UserInfoService userInfoService) {
        return new ConversationFacade(
                conversationService,
                mock(ConversationSyncService.class),
                mock(ReadStateService.class),
                mock(MessageHistoryQueryService.class),
                userInfoService,
                mock(GroupMembershipQueryService.class),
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
