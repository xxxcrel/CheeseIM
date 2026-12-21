package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.dto.conversation.PullMessages;
import com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.api.permission.ConversationPermissionRequest;
import com.cheeseocean.im.common.api.permission.PermissionCheckResult;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.postbook.service.permission.ConversationPermissionServiceImpl;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P0-05 边界测试：验证删除/清空会话后迟到消息（如 deletedSeq=104 后迟到 102）不得恢复为可见内容。
 *
 * @author xxxcrel
 */
class P005DeleteAndLateHistoryTest {

    @Test
    void lateHistory102BelowDeletedSeq104ShouldNotResurrectOnPullOrPermissionCheck() {
        ConversationService conversationService = mock(ConversationService.class);
        UserConversationSyncPointRepository syncPointRepo = mock(UserConversationSyncPointRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQueryService = mock(MessageHistoryQueryService.class);
        ReadStateService readStateService = mock(ReadStateService.class);

        UserConversation uc = new UserConversation();
        uc.setOwnerUserId("u1");
        uc.setConversationId("s:u1:u2");
        when(conversationService.getConversations("u1", List.of("s:u1:u2"))).thenReturn(List.of(uc));

        // 用户在 104 删除会话（deletedSeq=104, minSeq=0），后续 105 新消息重建了会话，但 102 迟到补写
        UserConversationSyncPoint sp = new UserConversationSyncPoint();
        sp.setUserId("u1");
        sp.setConversationId("s:u1:u2");
        sp.setMinSeq(0L);
        sp.setDeletedSeq(104L);
        sp.setMaxSeq(105L);
        when(syncPointRepo.findByIds("u1", List.of("s:u1:u2"))).thenReturn(List.of(sp));
        when(syncPointRepo.find("u1", "s:u1:u2")).thenReturn(Optional.of(sp));
        when(syncPointRepo.getMinSeq("u1", "s:u1:u2")).thenReturn(0L);
        when(syncPointRepo.getDeletedSeq("u1", "s:u1:u2")).thenReturn(104L);
        when(stateStore.getUserMaxSeqBatch("u1", List.of("s:u1:u2"))).thenReturn(Map.of("s:u1:u2", 105L));

        ConversationSyncServiceImpl syncService = new ConversationSyncServiceImpl(
                conversationService, null, syncPointRepo, stateStore, historyQueryService, readStateService);

        // 客户端收到修复通知后尝试补拉 [102, 102]
        SeqRangeRequest req = new SeqRangeRequest();
        req.setConversationId("s:u1:u2");
        req.setBeginSeq(102L);
        req.setEndSeq(102L);
        PullMessages pulled = syncService.pullMessagesBySeqRanges("u1", List.of(req), 100);

        assertTrue(pulled.getMessagesByConversation().get("s:u1:u2").isEmpty(),
                "deletedSeq=104 之前的迟到消息 102 不得被补拉恢复");
        assertEquals(Boolean.TRUE, pulled.getCompletedByConversation().get("s:u1:u2"));
        verify(historyQueryService, never()).pullMessagesPageBySeqRange(anyString(), anyLong(), anyLong(), anyInt());

        // 历史查询权限下界同样必须取 max(minSeq, deletedSeq) = 104
        @SuppressWarnings("unchecked")
        ObjectProvider<UserConversationSyncPointRepository> syncPointProvider = mock(ObjectProvider.class);
        when(syncPointProvider.getIfAvailable()).thenReturn(syncPointRepo);
        ConversationPermissionServiceImpl permissionService =
                new ConversationPermissionServiceImpl(mock(GroupMemberRepository.class), null, syncPointProvider);
        ConversationPermissionRequest permReq = new ConversationPermissionRequest();
        permReq.setUserId("u1");
        permReq.setConversationId("s:u1:u2");
        PermissionCheckResult perm = permissionService.check(permReq);
        assertTrue(perm.isAllowed());
        assertEquals(104L, perm.getMinSeq(), "权限可见下界必须综合 minSeq 与 deletedSeq");
    }
}
