package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.GroupMember;
import com.cheeseocean.im.common.api.business.domain.GroupMemberEpoch;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.dto.conversation.ConversationReadSnapshot;
import com.cheeseocean.im.common.api.dto.conversation.MemberVersionRange;
import com.cheeseocean.im.common.api.dto.conversation.PullMessages;
import com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SeqRangePage;
import com.cheeseocean.im.common.api.enums.GroupStatusEnum;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P1-01 验收测试：10 万人超级群仅发一条消息、提示全部丢失且提示节点重启后，
 * 尾部授权成员仍可通过主动同步发现并拉取该消息，发送者自身不增加未读，非成员零越权可见。
 *
 * @author xxxcrel
 */
class P101SuperGroupTailDiscoveryTest {

    @Test
    void tailAuthorizedMemberMustDiscoverAndPullSingleMessageEvenWhenAllNudgesAreLostAndNodeRestarted() {
        ConversationService conversationService = mock(ConversationService.class);
        UserConversationSyncPointRepository syncPointRepo = mock(UserConversationSyncPointRepository.class);
        GroupRepository groupRepo = mock(GroupRepository.class);
        GroupMemberRepository memberRepo = mock(GroupMemberRepository.class);
        GroupMemberEpochRepository epochRepo = mock(GroupMemberEpochRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQuery = mock(MessageHistoryQueryService.class);
        ReadStateService readStateService = mock(ReadStateService.class);

        Group megaGroup = new Group();
        megaGroup.setGroupId("mega-100k");
        megaGroup.setGroupType(GroupTypeEnum.SUPER_GROUP);
        megaGroup.setStatus(GroupStatusEnum.NORMAL);
        megaGroup.setMembershipVersion(1L);

        // 尾部第 100,000 号成员无持久化 UserConversation 行，且提示已丢失/节点已重启
        when(conversationService.getAllConversations("member-100000")).thenReturn(List.of());
        when(conversationService.getConversations("member-100000", List.of("g:mega-100k"))).thenReturn(List.of());
        when(memberRepo.findGroupIdsByUserId("member-100000")).thenReturn(List.of("mega-100k"));
        when(groupRepo.findByIds(List.of("mega-100k"))).thenReturn(List.of(megaGroup));
        GroupMember tailMember = new GroupMember();
        tailMember.setGroupId("mega-100k");
        tailMember.setUserId("member-100000");
        when(memberRepo.findInGroups("member-100000", List.of("mega-100k"))).thenReturn(List.of(tailMember));
        when(memberRepo.existsByGroupAndUser("mega-100k", "member-100000")).thenReturn(true);

        GroupMemberEpoch tailEpoch = new GroupMemberEpoch();
        tailEpoch.setGroupId("mega-100k");
        tailEpoch.setUserId("member-100000");
        tailEpoch.setJoinedVersion(1L);
        tailEpoch.setLeftVersionExclusive(Long.MAX_VALUE);
        when(epochRepo.findForUser("member-100000", List.of("mega-100k"))).thenReturn(List.of(tailEpoch));

        // 模拟提示节点重启 & Redis 冷缓存丢失，仅靠持久化历史恢复水位=1
        when(stateStore.getConversationPublishedBatch(anyList())).thenReturn(Map.of());
        when(historyQuery.findMaxPersistedSeq(eq("g:mega-100k"), anyList())).thenReturn(1L);

        Message onlyMsg = new Message();
        onlyMsg.setSeq(1L);
        onlyMsg.setServerMsgId("srv-mega-1");
        onlyMsg.setSenderId("member-1");
        onlyMsg.setGroupId("mega-100k");
        onlyMsg.setMembershipVersion(1L);
        SeqRangePage page = new SeqRangePage();
        page.setMessages(List.of(onlyMsg));
        page.setCoveredEndSeq(1L);
        page.setNextBeginSeq(2L);
        page.setCompleted(true);
        when(historyQuery.pullMessagesPageBySeqRange(eq("g:mega-100k"), eq(1L), eq(1L), anyInt()))
                .thenReturn(page);
        when(historyQuery.pullMessagesPageBySeqRange(eq("g:mega-100k"), eq(1L), eq(1L), anyInt(), any()))
                .thenReturn(page);

        ConversationSyncServiceImpl syncService = new ConversationSyncServiceImpl(
                conversationService, syncPointRepo, groupRepo, memberRepo, epochRepo,
                stateStore, historyQuery, readStateService);

        // 1. 尾部成员主动全量查水位（未传 conversationIds）即可发现 g:mega-100k -> 1
        Map<String, Long> maxSeqs = syncService.getConversationMaxSeqs("member-100000", null);
        assertEquals(Map.of("g:mega-100k", 1L), maxSeqs);

        // 2. 尾部成员按水位拉取 [1, 1] 拿到唯一消息
        SeqRangeRequest req = new SeqRangeRequest();
        req.setConversationId("g:mega-100k");
        req.setBeginSeq(1L);
        req.setEndSeq(1L);
        PullMessages pulled = syncService.pullMessagesBySeqRanges("member-100000", List.of(req), 100);
        assertEquals(List.of("srv-mega-1"),
                pulled.getMessagesByConversation().get("g:mega-100k").stream().map(Message::getServerMsgId).toList());
        assertEquals(Boolean.TRUE, pulled.getCompletedByConversation().get("g:mega-100k"));

        // 3. 发送者自身查询读快照，未读必须为 0（不计入自己发的消息）
        when(conversationService.getConversations("member-1", List.of("g:mega-100k"))).thenReturn(List.of());
        GroupMember senderMember = new GroupMember();
        senderMember.setGroupId("mega-100k");
        senderMember.setUserId("member-1");
        when(memberRepo.findInGroups("member-1", List.of("mega-100k"))).thenReturn(List.of(senderMember));
        when(memberRepo.existsByGroupAndUser("mega-100k", "member-1")).thenReturn(true);
        GroupMemberEpoch senderEpoch = new GroupMemberEpoch();
        senderEpoch.setGroupId("mega-100k");
        senderEpoch.setUserId("member-1");
        senderEpoch.setJoinedVersion(1L);
        senderEpoch.setLeftVersionExclusive(Long.MAX_VALUE);
        when(epochRepo.findForUser("member-1", List.of("mega-100k"))).thenReturn(List.of(senderEpoch));
        when(historyQuery.countUnreadMessagesBatch(eq("member-1"), anyList()))
                .thenReturn(Map.of("g:mega-100k", 0L));

        Map<String, ConversationReadSnapshot> senderSnap =
                syncService.getConversationReadSnapshots("member-1", List.of("g:mega-100k"));
        assertEquals(0, senderSnap.get("g:mega-100k").getUnreadCount());

        // 4. 非成员查询零越权可见
        when(conversationService.getConversations("outsider", List.of("g:mega-100k"))).thenReturn(List.of());
        when(memberRepo.findInGroups("outsider", List.of("mega-100k"))).thenReturn(List.of());
        Map<String, Long> outsiderMax = syncService.getConversationMaxSeqs("outsider", List.of("g:mega-100k"));
        assertFalse(outsiderMax.containsKey("g:mega-100k"));
        assertTrue(outsiderMax.isEmpty());
    }
}
