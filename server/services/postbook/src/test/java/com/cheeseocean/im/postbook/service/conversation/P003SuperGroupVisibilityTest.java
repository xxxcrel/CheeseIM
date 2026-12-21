package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.GroupMember;
import com.cheeseocean.im.common.api.business.domain.GroupMemberEpoch;
import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dto.conversation.ConversationReadSnapshot;
import com.cheeseocean.im.common.api.dto.conversation.DeliverySeqUpdate;
import com.cheeseocean.im.common.api.dto.conversation.MemberVersionRange;
import com.cheeseocean.im.common.api.dto.conversation.PullMessages;
import com.cheeseocean.im.common.api.dto.conversation.ReadSeqUpdate;
import com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SeqRangePage;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.GroupStatusEnum;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.store.delivery.DeliveryStateStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * P0-03 超级群可见水位、单查与批查一致性、成员区间与冷缓存恢复全场景反例回归测试。
 *
 * @author xxxcrel
 */
class P003SuperGroupVisibilityTest {

    @Test
    void counterexample1ContinuousSuperGroupMemberIgnoresStalePersonalCacheAcrossAllPaths() {
        // 持续在群（epoch [1, MAX)），个人热缓存 uc:max=100、个人库 sync_point=100，
        // 群升级为 SUPER_GROUP 后发布并落库至 101（v2）。
        String userId = "u1";
        String superConvId = "g:super-1";
        String privateConvId = "s:u1:u2";

        ConversationService conversationService = mock(ConversationService.class);
        UserConversation superView = groupView(userId, superConvId, "super-1");
        UserConversation privateView = privateView(userId, privateConvId, "u2");
        when(conversationService.getConversation(userId, superConvId)).thenReturn(superView);
        when(conversationService.getConversations(userId, List.of(superConvId))).thenReturn(List.of(superView));
        when(conversationService.getConversations(userId, List.of(superConvId, privateConvId)))
                .thenReturn(List.of(superView, privateView));

        GroupRepository groupRepo = mock(GroupRepository.class);
        Group superGroup = group("super-1", GroupTypeEnum.SUPER_GROUP, 2L);
        when(groupRepo.findById("super-1")).thenReturn(Optional.of(superGroup));
        when(groupRepo.findByIds(anyList())).thenReturn(List.of(superGroup));

        GroupMemberRepository memberRepo = mock(GroupMemberRepository.class);
        when(memberRepo.existsByGroupAndUser("super-1", userId)).thenReturn(true);

        GroupMemberEpochRepository epochRepo = mock(GroupMemberEpochRepository.class);
        when(epochRepo.findForUser(eq(userId), anyList()))
                .thenReturn(List.of(epoch("super-1", userId, 1L, Long.MAX_VALUE)));

        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        UserConversationSyncPoint spSuper = syncPoint(userId, superConvId, 100L, 100L, 0L);
        UserConversationSyncPoint spPrivate = syncPoint(userId, privateConvId, 50L, 50L, 0L);
        when(syncPoints.findByIds(eq(userId), anyList())).thenReturn(List.of(spSuper, spPrivate));
        when(syncPoints.getReadSeq(userId, superConvId)).thenReturn(100L);

        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        // 旧个人缓存与旧未读 0 滞留，模拟升级前普通群残留。
        when(stateStore.getUserMaxSeq(userId, superConvId)).thenReturn(100L);
        when(stateStore.getUserMaxSeqBatch(eq(userId), anyList())).thenReturn(Map.of(superConvId, 100L, privateConvId, 50L));
        when(stateStore.getUserMaxSeq(userId, privateConvId)).thenReturn(50L);
        when(stateStore.getUserReadSeq(userId, superConvId)).thenReturn(100L);
        when(stateStore.getUserReadSeqBatch(eq(userId), anyList())).thenReturn(Map.of(superConvId, 100L, privateConvId, 50L));
        when(stateStore.getUnreadOrNull(userId, superConvId)).thenReturn(0);
        when(stateStore.getConversationPublished(superConvId))
                .thenReturn(new ConversationStateStore.PublishedProgress(101L, 2L));
        when(stateStore.getConversationPublishedBatch(anyList()))
                .thenReturn(Map.of(superConvId, new ConversationStateStore.PublishedProgress(101L, 2L)));
        when(stateStore.advanceReadSeqOnly(userId, superConvId, 101L, 100L, 101L))
                .thenReturn(new ConversationStateStore.ReadState(101L, 0, true));

        MessageHistoryQueryService historyQuery = mock(MessageHistoryQueryService.class);
        SeqRangePage page101 = new SeqRangePage();
        page101.setMessages(List.of(groupMessage("super-1", 101L, 2L)));
        page101.setCoveredEndSeq(101L);
        page101.setNextBeginSeq(102L);
        page101.setCompleted(true);
        when(historyQuery.pullMessagesPageBySeqRange(eq(superConvId), eq(101L), eq(101L), anyInt(), anyList()))
                .thenReturn(page101);
        when(historyQuery.countUnreadMessages(eq(superConvId), eq(userId), eq(100L), eq(101L), anyList()))
                .thenReturn(1L);

        ConversationVisibilityResolver resolver = new ConversationVisibilityResolver(
                stateStore, syncPoints, groupRepo, memberRepo, epochRepo);
        ReadStateServiceImpl readService = new ReadStateServiceImpl(
                conversationService, stateStore, mock(ReadSeqPersistenceWriter.class),
                mock(ConversationVersionLogRepository.class), mock(ConversationControlEventRepository.class),
                null, null, resolver, new ObjectMapper(), null, historyQuery);
        ConversationSyncServiceImpl syncService = new ConversationSyncServiceImpl(
                conversationService, syncPoints, groupRepo, memberRepo, epochRepo,
                stateStore, historyQuery, readService);

        DeliveryStateStore deliveryStore = mock(DeliveryStateStore.class);
        when(deliveryStore.advance(userId, "dev-1", superConvId, 101L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(101L, true));
        DeliveryStateServiceImpl deliveryService = new DeliveryStateServiceImpl(
                conversationService, deliveryStore, mock(DeliverySeqPersistenceWriter.class),
                mock(ConversationControlEventRepository.class), null, null, resolver,
                new ObjectMapper(), 7L, Runnable::run, false, historyQuery);

        // 1. 单查与批查均返回 101（不被旧 uc:max=100 / sync_point=100 截断）。
        assertEquals(101L, syncService.getConversationMaxSeqs(userId, List.of(superConvId)).get(superConvId));
        Map<String, Long> batchMax = syncService.getConversationMaxSeqs(userId, List.of(superConvId, privateConvId));
        assertEquals(101L, batchMax.get(superConvId));
        assertEquals(50L, batchMax.get(privateConvId));

        // 2. 补拉 [101, 101] 成功命中历史并返回 101。
        PullMessages pulled = syncService.pullMessagesBySeqRanges(userId, List.of(range(superConvId, 101L, 101L)), 50);
        assertEquals(1, pulled.getMessagesByConversation().get(superConvId).size());
        assertEquals(101L, pulled.getMessagesByConversation().get(superConvId).get(0).getSeq());
        assertEquals(101L, pulled.getEndSeqByConversation().get(superConvId));
        assertTrue(pulled.getCompletedByConversation().get(superConvId));

        // 3. 读快照忽略陈旧 uc:unread=0，按历史准确得出 unread=1 且不调用 warmUnreadState 污染个人缓存。
        Map<String, ConversationReadSnapshot> snapshots =
                syncService.getConversationReadSnapshots(userId, List.of(superConvId));
        assertEquals(101L, snapshots.get(superConvId).getMaxSeq());
        assertEquals(1L, snapshots.get(superConvId).getUnreadCount());
        verify(stateStore, never()).warmUnreadState(eq(userId), eq(superConvId), anyLong(), anyLong(), anyInt());

        // 4. 已读上限与送达上限均允许推进到 101，且超级群已读走 advanceReadSeqOnly 清理残留个人键。
        ReadSeqUpdate readUpdate = readService.acknowledge(userId, superConvId, 101L);
        assertNotNull(readUpdate);
        assertEquals(101L, readUpdate.getReadSeq());
        assertTrue(readUpdate.isChanged());
        verify(stateStore).advanceReadSeqOnly(userId, superConvId, 101L, 100L, 101L);

        DeliverySeqUpdate deliveryUpdate = deliveryService.acknowledge(userId, "dev-1", superConvId, 101L, "op-101");
        assertNotNull(deliveryUpdate);
        assertEquals(101L, deliveryUpdate.getDeliveredSeq());
    }

    @Test
    void counterexample2SingleAndBatchQueriesStayConsistentWhenPersonalHotCacheIsCold() {
        // 个人热缓存缺失（uc:max=null），个人库 sync_point=100，群热缓存 conv:maxSeq=101：
        // - NORMAL_GROUP：维持个人可见范围 → 单查 == 批查 == 100
        // - SUPER_GROUP：采用群级发布进度 → 单查 == 批查 == 101
        String userId = "u1";
        String normalConv = "g:normal-1";
        String superConv = "g:super-2";

        ConversationService conversationService = mock(ConversationService.class);
        UserConversation normalView = groupView(userId, normalConv, "normal-1");
        UserConversation superView = groupView(userId, superConv, "super-2");
        when(conversationService.getConversations(userId, List.of(normalConv))).thenReturn(List.of(normalView));
        when(conversationService.getConversations(userId, List.of(superConv))).thenReturn(List.of(superView));
        when(conversationService.getConversations(userId, List.of(normalConv, superConv)))
                .thenReturn(List.of(normalView, superView));

        Group normalGroup = group("normal-1", GroupTypeEnum.NORMAL_GROUP, 1L);
        Group superGroup = group("super-2", GroupTypeEnum.SUPER_GROUP, 2L);
        GroupRepository groupRepo = mock(GroupRepository.class);
        when(groupRepo.findById("normal-1")).thenReturn(Optional.of(normalGroup));
        when(groupRepo.findById("super-2")).thenReturn(Optional.of(superGroup));
        when(groupRepo.findByIds(anyList())).thenReturn(List.of(normalGroup, superGroup));

        GroupMemberEpochRepository epochRepo = mock(GroupMemberEpochRepository.class);
        when(epochRepo.findForUser(eq(userId), anyList())).thenReturn(List.of(
                epoch("normal-1", userId, 1L, Long.MAX_VALUE),
                epoch("super-2", userId, 1L, Long.MAX_VALUE)));

        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        when(syncPoints.findByIds(eq(userId), anyList())).thenReturn(List.of(
                syncPoint(userId, normalConv, 100L, 80L, 0L),
                syncPoint(userId, superConv, 100L, 80L, 0L)));

        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        when(stateStore.getUserMaxSeq(anyString(), anyString())).thenReturn(null);
        when(stateStore.getUserMaxSeqBatch(eq(userId), anyList())).thenReturn(Map.of());
        when(stateStore.getConversationPublished(normalConv))
                .thenReturn(new ConversationStateStore.PublishedProgress(101L, 1L));
        when(stateStore.getConversationPublished(superConv))
                .thenReturn(new ConversationStateStore.PublishedProgress(101L, 2L));
        when(stateStore.getConversationPublishedBatch(anyList())).thenReturn(Map.of(
                normalConv, new ConversationStateStore.PublishedProgress(101L, 1L),
                superConv, new ConversationStateStore.PublishedProgress(101L, 2L)));

        ConversationSyncServiceImpl syncService = new ConversationSyncServiceImpl(
                conversationService, syncPoints, groupRepo, mock(GroupMemberRepository.class),
                epochRepo, stateStore, mock(MessageHistoryQueryService.class), null);

        long normalSingle = syncService.getConversationMaxSeqs(userId, List.of(normalConv)).get(normalConv);
        long superSingle = syncService.getConversationMaxSeqs(userId, List.of(superConv)).get(superConv);
        Map<String, Long> batch = syncService.getConversationMaxSeqs(userId, List.of(normalConv, superConv));

        assertEquals(100L, normalSingle);
        assertEquals(normalSingle, batch.get(normalConv));
        assertEquals(101L, superSingle);
        assertEquals(superSingle, batch.get(superConv));
    }

    @Test
    void counterexample3ColdRedisNeverLeaksSequenceReservationUpperBound500() {
        // 个人热缓存与群热缓存全缺失，号段库预留到 500（不再参与任何读路径），
        // 历史存储实际仅落盘至 101（空会话为 0）。
        String userId = "u1";
        String superConv = "g:cold-super";
        String emptySuperConv = "g:empty-super";

        ConversationService conversationService = mock(ConversationService.class);
        UserConversation v1 = groupView(userId, superConv, "cold-super");
        UserConversation v2 = groupView(userId, emptySuperConv, "empty-super");
        when(conversationService.getConversations(userId, List.of(superConv))).thenReturn(List.of(v1));
        when(conversationService.getConversations(userId, List.of(superConv, emptySuperConv)))
                .thenReturn(List.of(v1, v2));

        Group g1 = group("cold-super", GroupTypeEnum.SUPER_GROUP, 2L);
        Group g2 = group("empty-super", GroupTypeEnum.SUPER_GROUP, 1L);
        GroupRepository groupRepo = mock(GroupRepository.class);
        when(groupRepo.findById("cold-super")).thenReturn(Optional.of(g1));
        when(groupRepo.findByIds(anyList())).thenReturn(List.of(g1, g2));

        GroupMemberEpochRepository epochRepo = mock(GroupMemberEpochRepository.class);
        when(epochRepo.findForUser(eq(userId), anyList())).thenReturn(List.of(
                epoch("cold-super", userId, 1L, Long.MAX_VALUE),
                epoch("empty-super", userId, 1L, Long.MAX_VALUE)));

        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        when(syncPoints.findByIds(eq(userId), anyList())).thenReturn(List.of());

        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        when(stateStore.getConversationPublished(anyString())).thenReturn(null);
        when(stateStore.getConversationPublishedBatch(anyList())).thenReturn(Map.of());

        MessageHistoryQueryService historyQuery = mock(MessageHistoryQueryService.class);
        when(historyQuery.findMaxPersistedSeq(eq(superConv), anyList())).thenReturn(101L);
        when(historyQuery.findMaxPersistedSeqBatch(anyList())).thenReturn(Map.of(superConv, 101L));

        ConversationSyncServiceImpl syncService = new ConversationSyncServiceImpl(
                conversationService, syncPoints, groupRepo, mock(GroupMemberRepository.class),
                epochRepo, stateStore, historyQuery, null);

        assertEquals(101L, syncService.getConversationMaxSeqs(userId, List.of(superConv)).get(superConv));
        Map<String, Long> batch = syncService.getConversationMaxSeqs(userId, List.of(superConv, emptySuperConv));
        assertEquals(101L, batch.get(superConv));
        assertEquals(0L, batch.get(emptySuperConv));
    }

    @Test
    void mixedColdBatchUsesOneFilteredHistoryQueryAndKeepsPersonalDeleteBoundary() {
        String userId = "u1";
        String personalConv = "s:u1:u2";
        String superConv = "g:versioned-super";
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        when(stateStore.getUserMaxSeqBatch(eq(userId), anyList())).thenReturn(Map.of());
        when(stateStore.getConversationPublishedBatch(anyList())).thenReturn(Map.of());

        UserConversationSyncPoint personalPoint = new UserConversationSyncPoint();
        personalPoint.setUserId(userId);
        personalPoint.setConversationId(personalConv);
        personalPoint.setMaxSeq(100L);
        personalPoint.setDeletedSeq(105L);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        when(syncPoints.findByIds(eq(userId), anyList())).thenReturn(List.of(personalPoint));

        GroupRepository groupRepo = mock(GroupRepository.class);
        Group group = group("versioned-super", GroupTypeEnum.SUPER_GROUP, 3L);
        when(groupRepo.findByIds(anyList())).thenReturn(List.of(group));
        GroupMemberEpochRepository epochRepo = mock(GroupMemberEpochRepository.class);
        when(epochRepo.findForUser(eq(userId), anyList()))
                .thenReturn(List.of(epoch("versioned-super", userId, 2L, Long.MAX_VALUE)));

        MessageHistoryQueryService historyQuery = mock(MessageHistoryQueryService.class);
        when(historyQuery.findMaxPersistedSeqBatch(anyList()))
                .thenReturn(Map.of(personalConv, 101L, superConv, 102L));

        ConversationVisibilityResolver resolver = new ConversationVisibilityResolver(
                stateStore, syncPoints, groupRepo, mock(GroupMemberRepository.class), epochRepo);
        Map<String, ConversationVisibilityResolver.VisibleConversationRange> ranges =
                resolver.resolveBatch(userId, List.of(personalConv, superConv), historyQuery);

        assertEquals(101L, ranges.get(personalConv).publishedMaxSeq());
        assertEquals(105L, ranges.get(personalConv).minSeq(), "删除边界仍限制个人历史拉取下界");
        assertEquals(102L, ranges.get(superConv).publishedMaxSeq());
        verify(historyQuery).findMaxPersistedSeqBatch(argThat(requests -> requests.size() == 2
                && requests.stream().anyMatch(request -> request.getConversationId().equals(personalConv))
                && requests.stream().anyMatch(request -> request.getConversationId().equals(superConv)
                        && request.getVisibleVersionRanges().equals(List.of(
                                new MemberVersionRange(2L, Long.MAX_VALUE))))));
        verify(historyQuery, never()).findMaxPersistedSeq(anyString(), any());
    }

    @Test
    void counterexample4Published101WithDurable100ReturnsIncompleteEmptyPageUntilHistoryCatchesUp() {
        String userId = "u1";
        String superConv = "g:lag-super";

        ConversationService conversationService = mock(ConversationService.class);
        when(conversationService.getConversations(userId, List.of(superConv)))
                .thenReturn(List.of(groupView(userId, superConv, "lag-super")));

        Group g = group("lag-super", GroupTypeEnum.SUPER_GROUP, 2L);
        GroupRepository groupRepo = mock(GroupRepository.class);
        when(groupRepo.findById("lag-super")).thenReturn(Optional.of(g));

        GroupMemberEpochRepository epochRepo = mock(GroupMemberEpochRepository.class);
        when(epochRepo.findForUser(eq(userId), anyList()))
                .thenReturn(List.of(epoch("lag-super", userId, 1L, Long.MAX_VALUE)));

        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        when(stateStore.getConversationPublished(superConv))
                .thenReturn(new ConversationStateStore.PublishedProgress(101L, 2L));

        SeqRangePage laggingEmpty = new SeqRangePage();
        laggingEmpty.setMessages(List.of());
        laggingEmpty.setCoveredEndSeq(100L);
        laggingEmpty.setNextBeginSeq(101L);
        laggingEmpty.setCompleted(false);

        SeqRangePage caughtUp = new SeqRangePage();
        caughtUp.setMessages(List.of(groupMessage("lag-super", 101L, 2L)));
        caughtUp.setCoveredEndSeq(101L);
        caughtUp.setNextBeginSeq(102L);
        caughtUp.setCompleted(true);

        MessageHistoryQueryService historyQuery = mock(MessageHistoryQueryService.class);
        when(historyQuery.pullMessagesPageBySeqRange(eq(superConv), eq(101L), eq(101L), anyInt(), anyList()))
                .thenReturn(laggingEmpty, caughtUp);

        ConversationSyncServiceImpl syncService = new ConversationSyncServiceImpl(
                conversationService, mock(UserConversationSyncPointRepository.class),
                groupRepo, mock(GroupMemberRepository.class), epochRepo, stateStore, historyQuery, null);

        // 第一次补拉：历史仅落盘至 100，返回空页但 completed=false 且 endSeq=100，保留下次拉取 101 能力。
        PullMessages first = syncService.pullMessagesBySeqRanges(userId, List.of(range(superConv, 101L, 101L)), 50);
        assertTrue(first.getMessagesByConversation().get(superConv).isEmpty());
        assertEquals(100L, first.getEndSeqByConversation().get(superConv));
        assertFalse(first.getCompletedByConversation().get(superConv));

        // 第二次补拉：历史追平至 101，返回消息 101 且 completed=true。
        PullMessages second = syncService.pullMessagesBySeqRanges(userId, List.of(range(superConv, 101L, 101L)), 50);
        assertEquals(1, second.getMessagesByConversation().get(superConv).size());
        assertEquals(101L, second.getMessagesByConversation().get(superConv).get(0).getSeq());
        assertTrue(second.getCompletedByConversation().get(superConv));
    }

    @Test
    void superGroupMemberWithoutPersistedViewRowCanDiscoverPullAndAckOnlyPostJoinMessages() {
        // 成员 u501 在 v2 加入并触发 500->501 升级为 SUPER_GROUP，因此没有 im_user_conversation 行。
        // 升级前 1..100 均属于 v1；升级后 101 属于 v2。
        String newMember = "u501";
        String superConv = "g:upgraded";

        ConversationService conversationService = mock(ConversationService.class);
        when(conversationService.getAllConversations(newMember)).thenReturn(List.of());
        when(conversationService.getConversations(eq(newMember), anyList())).thenReturn(List.of());
        when(conversationService.getConversation(newMember, superConv)).thenReturn(null);

        Group upgraded = group("upgraded", GroupTypeEnum.SUPER_GROUP, 2L);
        GroupRepository groupRepo = mock(GroupRepository.class);
        when(groupRepo.findById("upgraded")).thenReturn(Optional.of(upgraded));
        when(groupRepo.findByIds(anyList())).thenReturn(List.of(upgraded));

        GroupMemberRepository memberRepo = mock(GroupMemberRepository.class);
        when(memberRepo.findGroupIdsByUserId(newMember)).thenReturn(List.of("upgraded"));
        when(memberRepo.existsByGroupAndUser("upgraded", newMember)).thenReturn(true);
        GroupMember membership = new GroupMember();
        membership.setGroupId("upgraded");
        membership.setUserId(newMember);
        when(memberRepo.findInGroups(eq(newMember), anyList())).thenReturn(List.of(membership));

        GroupMemberEpochRepository epochRepo = mock(GroupMemberEpochRepository.class);
        when(epochRepo.findForUser(eq(newMember), anyList()))
                .thenReturn(List.of(epoch("upgraded", newMember, 2L, Long.MAX_VALUE)));

        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        // 阶段 A：尚无 v2 消息，群最新为 (100, v1)，u501 的 epoch [2, MAX) 不覆盖 v1。
        when(stateStore.getConversationPublished(superConv))
                .thenReturn(new ConversationStateStore.PublishedProgress(100L, 1L));

        MessageHistoryQueryService historyQuery = mock(MessageHistoryQueryService.class);
        when(historyQuery.findMaxPersistedSeq(eq(superConv), anyList())).thenReturn(0L);

        ConversationVisibilityResolver resolver = new ConversationVisibilityResolver(
                stateStore, mock(UserConversationSyncPointRepository.class), groupRepo, memberRepo, epochRepo);
        ReadStateServiceImpl readService = new ReadStateServiceImpl(
                conversationService, stateStore, mock(ReadSeqPersistenceWriter.class),
                mock(ConversationVersionLogRepository.class), mock(ConversationControlEventRepository.class),
                null, null, resolver, new ObjectMapper(), null, historyQuery);
        ConversationSyncServiceImpl syncService = new ConversationSyncServiceImpl(
                conversationService, mock(UserConversationSyncPointRepository.class),
                groupRepo, memberRepo, epochRepo, stateStore, historyQuery, readService);

        // u501 在全量与显式查询下均发现超级群，但 v1 消息对其不可见，maxSeq=0。
        assertEquals(0L, syncService.getConversationMaxSeqs(newMember, List.of()).get(superConv));
        assertEquals(0L, syncService.getConversationMaxSeqs(newMember, List.of(superConv)).get(superConv));

        // 阶段 B：v2 消息 101 发布后，u501 立刻可见 maxSeq=101 且可确认已读。
        when(stateStore.getConversationPublished(superConv))
                .thenReturn(new ConversationStateStore.PublishedProgress(101L, 2L));
        when(stateStore.advanceReadSeqOnly(newMember, superConv, 101L, 0L, 101L))
                .thenReturn(new ConversationStateStore.ReadState(101L, 0, true));

        assertEquals(101L, syncService.getConversationMaxSeqs(newMember, List.of(superConv)).get(superConv));
        ReadSeqUpdate read = readService.acknowledge(newMember, superConv, 101L);
        assertNotNull(read);
        assertEquals(101L, read.getReadSeq());
        assertTrue(read.isChanged());
    }

    @Test
    void leaveAndRejoinMultiEpochAndClearHistoryMinSeqPreventAwayPeriodLeak() {
        // u2 在 v1 入群，v2 退群，v4 重新入群 -> epochs = [1, 2) U [4, MAX)。
        // 历史消息：99(v1), 100(v1), 101(v2 离群), 102(v3 离群), 103(v4 重入后)。
        String userId = "u2";
        String superConv = "g:rejoin";

        ConversationService conversationService = mock(ConversationService.class);
        when(conversationService.getConversations(userId, List.of(superConv)))
                .thenReturn(List.of(groupView(userId, superConv, "rejoin")));

        Group g = group("rejoin", GroupTypeEnum.SUPER_GROUP, 4L);
        GroupRepository groupRepo = mock(GroupRepository.class);
        when(groupRepo.findById("rejoin")).thenReturn(Optional.of(g));

        GroupMemberEpochRepository epochRepo = mock(GroupMemberEpochRepository.class);
        when(epochRepo.findForUser(eq(userId), anyList())).thenReturn(List.of(
                epoch("rejoin", userId, 1L, 2L),
                epoch("rejoin", userId, 4L, Long.MAX_VALUE)));

        // 清空水位 minSeq=100，已读 readSeq=50（冷启动 Redis 为空）。
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        when(syncPoints.findByIds(eq(userId), anyList()))
                .thenReturn(List.of(syncPoint(userId, superConv, 0L, 50L, 100L)));
        when(syncPoints.getReadSeq(userId, superConv)).thenReturn(50L);

        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        // 阶段 1：离群期最新消息为 (102, v3)，不在 [1,2) U [4,MAX) 内 -> 必须回源历史得出 100（绝不返回 102）。
        when(stateStore.getConversationPublished(superConv))
                .thenReturn(new ConversationStateStore.PublishedProgress(102L, 3L));

        InMemoryEpochHistoryQuery historyQuery = new InMemoryEpochHistoryQuery(Map.of(
                superConv, List.of(
                        groupMessage("rejoin", 99L, 1L),
                        groupMessage("rejoin", 100L, 1L),
                        groupMessage("rejoin", 101L, 2L),
                        groupMessage("rejoin", 102L, 3L))));

        ConversationSyncServiceImpl syncService = new ConversationSyncServiceImpl(
                conversationService, syncPoints, groupRepo, mock(GroupMemberRepository.class),
                epochRepo, stateStore, historyQuery, null);

        assertEquals(100L, syncService.getConversationMaxSeqs(userId, List.of(superConv)).get(superConv));
        // 已清空至 100，读快照有效下界为 max(readSeq=50, minSeq=100) = 100，未读应为 0。
        assertEquals(0L, syncService.getConversationReadSnapshots(userId, List.of(superConv))
                .get(superConv).getUnreadCount());

        // 阶段 2：v4 新消息 103 发布并落库。
        historyQuery.add(superConv, groupMessage("rejoin", 103L, 4L));
        when(stateStore.getConversationPublished(superConv))
                .thenReturn(new ConversationStateStore.PublishedProgress(103L, 4L));

        assertEquals(103L, syncService.getConversationMaxSeqs(userId, List.of(superConv)).get(superConv));
        // 拉取 [1..103]：minSeq=100 裁掉 99/100，epoch 裁掉离群消息 101/102，仅返回 [103]。
        PullMessages pulled = syncService.pullMessagesBySeqRanges(userId, List.of(range(superConv, 1L, 103L)), 50);
        assertEquals(List.of(103L), pulled.getMessagesByConversation().get(superConv).stream()
                .map(Message::getSeq).toList());
        // 读快照未读仅统计 (100, 103] 内落入 [1,2) U [4,MAX) 的消息 -> 精确为 1（绝不是 3）。
        assertEquals(1L, syncService.getConversationReadSnapshots(userId, List.of(superConv))
                .get(superConv).getUnreadCount());
    }

    @Test
    void failClosedWhenGroupEpochsMissingOrAlreadyClosed() {
        String userId = "u-ex";
        String superConv = "g:closed";

        ConversationService conversationService = mock(ConversationService.class);
        when(conversationService.getConversation(userId, superConv))
                .thenReturn(groupView(userId, superConv, "closed"));
        when(conversationService.getConversations(userId, List.of(superConv)))
                .thenReturn(List.of(groupView(userId, superConv, "closed")));

        Group g = group("closed", GroupTypeEnum.SUPER_GROUP, 3L);
        GroupRepository groupRepo = mock(GroupRepository.class);
        when(groupRepo.findById("closed")).thenReturn(Optional.of(g));

        GroupMemberEpochRepository epochRepo = mock(GroupMemberEpochRepository.class);
        // 仅存在已关闭 epoch [1, 2)，无开放区间 -> 授权/版本不可确认，必须 fail-closed。
        when(epochRepo.findForUser(eq(userId), anyList()))
                .thenReturn(List.of(epoch("closed", userId, 1L, 2L)));

        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        when(stateStore.getConversationPublished(superConv))
                .thenReturn(new ConversationStateStore.PublishedProgress(105L, 3L));
        MessageHistoryQueryService historyQuery = mock(MessageHistoryQueryService.class);

        ConversationVisibilityResolver resolver = new ConversationVisibilityResolver(
                stateStore, mock(UserConversationSyncPointRepository.class),
                groupRepo, mock(GroupMemberRepository.class), epochRepo);
        ReadStateServiceImpl readService = new ReadStateServiceImpl(
                conversationService, stateStore, mock(ReadSeqPersistenceWriter.class),
                mock(ConversationVersionLogRepository.class), mock(ConversationControlEventRepository.class),
                null, null, resolver, new ObjectMapper(), null, historyQuery);
        DeliveryStateServiceImpl deliveryService = new DeliveryStateServiceImpl(
                conversationService, mock(DeliveryStateStore.class), mock(DeliverySeqPersistenceWriter.class),
                mock(ConversationControlEventRepository.class), null, null, resolver,
                new ObjectMapper(), 7L, Runnable::run, false, historyQuery);
        ConversationSyncServiceImpl syncService = new ConversationSyncServiceImpl(
                conversationService, mock(UserConversationSyncPointRepository.class),
                groupRepo, mock(GroupMemberRepository.class), epochRepo, stateStore, historyQuery, readService);

        assertTrue(syncService.getConversationMaxSeqs(userId, List.of(superConv)).isEmpty());
        PullMessages pulled = syncService.pullMessagesBySeqRanges(userId, List.of(range(superConv, 1L, 105L)), 50);
        assertTrue(pulled.getMessagesByConversation().get(superConv).isEmpty());
        verifyNoInteractions(historyQuery);
        assertNull(readService.acknowledge(userId, superConv, 105L));
        assertNull(deliveryService.acknowledge(userId, "dev-1", superConv, 105L, "op-x"));
    }

    private static Group group(String groupId, GroupTypeEnum type, long membershipVersion) {
        Group group = new Group();
        group.setGroupId(groupId);
        group.setGroupType(type);
        group.setStatus(GroupStatusEnum.NORMAL);
        group.setMembershipVersion(membershipVersion);
        return group;
    }

    private static GroupMemberEpoch epoch(String groupId, String userId, long joined, long leftExclusive) {
        GroupMemberEpoch epoch = new GroupMemberEpoch();
        epoch.setEpochId(groupId + ":" + userId + ":" + joined);
        epoch.setGroupId(groupId);
        epoch.setUserId(userId);
        epoch.setJoinedVersion(joined);
        epoch.setLeftVersionExclusive(leftExclusive);
        return epoch;
    }

    private static UserConversation groupView(String owner, String convId, String groupId) {
        UserConversation view = new UserConversation();
        view.setOwnerUserId(owner);
        view.setConversationId(convId);
        view.setChatType(ChatType.GROUP.getCode());
        view.setTargetId(groupId);
        return view;
    }

    private static UserConversation privateView(String owner, String convId, String peer) {
        UserConversation view = new UserConversation();
        view.setOwnerUserId(owner);
        view.setConversationId(convId);
        view.setChatType(ChatType.PRIVATE.getCode());
        view.setTargetId(peer);
        return view;
    }

    private static UserConversationSyncPoint syncPoint(
            String userId, String convId, long maxSeq, long readSeq, long minSeq) {
        UserConversationSyncPoint sp = new UserConversationSyncPoint();
        sp.setUserId(userId);
        sp.setConversationId(convId);
        sp.setMaxSeq(maxSeq);
        sp.setReadSeq(readSeq);
        sp.setMinSeq(minSeq);
        return sp;
    }

    private static SeqRangeRequest range(String convId, long beginSeq, long endSeq) {
        SeqRangeRequest req = new SeqRangeRequest();
        req.setConversationId(convId);
        req.setBeginSeq(beginSeq);
        req.setEndSeq(endSeq);
        return req;
    }

    private static Message groupMessage(String groupId, long seq, long membershipVersion) {
        Message msg = new Message();
        msg.setSeq(seq);
        msg.setServerMsgId("srv-" + seq);
        msg.setClientMsgId("cli-" + seq);
        msg.setSenderId("sender-" + seq);
        msg.setGroupId(groupId);
        msg.setChatType(ChatType.GROUP);
        msg.setContentType(ContentType.TEXT);
        msg.setMembershipVersion(membershipVersion);
        return msg;
    }

    /** 基于真实版本区间过滤语义的内存历史查询替身，用于端到端验证单查/批查/补拉/未读一致性。 */
    private static final class InMemoryEpochHistoryQuery implements MessageHistoryQueryService {
        private final Map<String, List<Message>> messagesByConv = new LinkedHashMap<>();

        InMemoryEpochHistoryQuery(Map<String, List<Message>> initial) {
            initial.forEach((k, v) -> messagesByConv.put(k, new ArrayList<>(v)));
        }

        void add(String convId, Message msg) {
            messagesByConv.computeIfAbsent(convId, ignored -> new ArrayList<>()).add(msg);
        }

        @Override
        public List<com.cheeseocean.im.common.api.dto.message.HistoryMessage> getConversationMessages(
                com.cheeseocean.im.common.api.session.SessionPrincipal session, String conversationId, int limit) {
            return List.of();
        }

        @Override
        public List<Message> pullMessagesBySeqRange(String conversationId, long beginSeq, long endSeq, int limit) {
            return pullMessagesPageBySeqRange(conversationId, beginSeq, endSeq, limit, null).getMessages();
        }

        @Override
        public SeqRangePage pullMessagesPageBySeqRange(
                String conversationId, long beginSeq, long endSeq, int limit,
                List<MemberVersionRange> visibleVersionRanges) {
            List<Message> matched = messagesByConv.getOrDefault(conversationId, List.of()).stream()
                    .filter(m -> m.getSeq() >= beginSeq && m.getSeq() <= endSeq)
                    .filter(m -> visibleVersionRanges == null
                            || MemberVersionRange.anyContains(visibleVersionRanges, m.getMembershipVersion()))
                    .limit(limit)
                    .toList();
            SeqRangePage page = new SeqRangePage();
            page.setMessages(new ArrayList<>(matched));
            page.setCoveredEndSeq(endSeq);
            page.setNextBeginSeq(endSeq + 1L);
            page.setCompleted(true);
            return page;
        }

        @Override
        public long countUnreadMessages(
                String conversationId, String readerUserId, long afterSeq, long upToSeq,
                List<MemberVersionRange> visibleVersionRanges) {
            return messagesByConv.getOrDefault(conversationId, List.of()).stream()
                    .filter(m -> m.getSeq() > afterSeq && m.getSeq() <= upToSeq)
                    .filter(m -> !readerUserId.equals(m.getSenderId()))
                    .filter(m -> visibleVersionRanges == null
                            || MemberVersionRange.anyContains(visibleVersionRanges, m.getMembershipVersion()))
                    .count();
        }

        @Override
        public long findMaxPersistedSeq(String conversationId, List<MemberVersionRange> visibleVersionRanges) {
            return messagesByConv.getOrDefault(conversationId, List.of()).stream()
                    .filter(m -> visibleVersionRanges == null
                            || MemberVersionRange.anyContains(visibleVersionRanges, m.getMembershipVersion()))
                    .mapToLong(Message::getSeq)
                    .max()
                    .orElse(0L);
        }
    }
}
