package com.cheeseocean.im.postbook.postbox;

import com.cheeseocean.im.common.api.business.domain.ConversationVersionLog;
import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.GroupMemberEpoch;
import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.dto.conversation.ConversationIncrementalSyncResult;
import com.cheeseocean.im.common.api.dto.conversation.ConversationReadSnapshot;
import com.cheeseocean.im.common.api.dto.conversation.MemberVersionRange;
import com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest;
import com.cheeseocean.im.common.api.dto.conversation.SetConversationRequest;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.GroupStatusEnum;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.core.business.repository.ConversationDeliveryPreferenceRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository.ConversationVersionAnchor;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.business.transaction.PersistenceTransactionExecutor;
import com.cheeseocean.im.common.core.cache.PostCommitCacheInvalidator;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.postbook.service.permission.ConversationPermissionServiceImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Codex 审阅修复回归测试（R1：P0-02/P0-03/P0-04/P1-01/P1-02/P1-03/P1-08）。
 */
class ConversationReviewRegressionTest {

    // ── P1-01: 空会话逻辑删除与冷删除防静默失败 ─────────────────────────────

    @Test
    void emptyConversationDeleteWritesZeroAndHidesUntilSeqOneArrives() {
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        ConversationPermissionServiceImpl permission = mock(ConversationPermissionServiceImpl.class);
        ConversationVisibilityResolver resolver = ConversationVisibilityResolver.basic(
                mock(ConversationStateStore.class), syncPoints);
        UserConversationRepository views = mock(UserConversationRepository.class);
        ConversationDeliveryPreferenceRepository prefs = mock(ConversationDeliveryPreferenceRepository.class);
        ConversationViewCache viewCache = new ConversationViewCache(
                views, prefs, mock(com.cheeseocean.im.common.core.cache.CacheStore.class),
                permission, mock(PostCommitCacheInvalidator.class),
                syncPoints, resolver, null);

        String convId = "s:u1:u2";
        UserConversationSyncPoint deletedEmpty = syncPoint("u2", convId, 0L, 0L, 0L, 0L);
        when(permission.filterAccessible("u2", List.of(convId))).thenReturn(Set.of(convId));
        when(syncPoints.findByIds("u2", List.of(convId))).thenReturn(List.of(deletedEmpty));

        assertTrue(viewCache.isLogicallyHidden("u2", convId), "deleted_seq=0 且 maxSeq=0 必须逻辑隐藏");
        assertTrue(viewCache.visibleIds("u2", List.of(convId)).isEmpty());

        // 收到 seq=1 (> deleted_seq=0) 后立即重现
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        when(stateStore.getConversationPublished(convId))
                .thenReturn(new ConversationStateStore.PublishedProgress(1L, 0L));
        ConversationVisibilityResolver activeResolver = ConversationVisibilityResolver.basic(stateStore, syncPoints);
        ConversationViewCache activeCache = new ConversationViewCache(
                views, prefs, mock(com.cheeseocean.im.common.core.cache.CacheStore.class),
                permission, mock(PostCommitCacheInvalidator.class),
                syncPoints, activeResolver, null);

        assertFalse(activeCache.isLogicallyHidden("u2", convId), "seq=1 > deleted_seq=0 必须重现");
        assertEquals(List.of(convId), activeCache.visibleIds("u2", List.of(convId)));
    }

    @Test
    void deleteConversationShouldQueryColdHistoryForSuperGroupAndRejectWhenDependenciesFail() {
        UserConversationRepository views = mock(UserConversationRepository.class);
        ConversationVersionLogRepository logs = mock(ConversationVersionLogRepository.class);
        ConversationDeliveryPreferenceRepository prefs = mock(ConversationDeliveryPreferenceRepository.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        GroupRepository groups = mock(GroupRepository.class);
        GroupMemberEpochRepository epochs = mock(GroupMemberEpochRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ConversationPermissionServiceImpl permission = mock(ConversationPermissionServiceImpl.class);
        PersistenceTransactionExecutor tx = Runnable::run;
        ConversationViewCache viewCache = mock(ConversationViewCache.class);
        MessageHistoryQueryService history = mock(MessageHistoryQueryService.class);

        String sgId = "mega-1";
        String convId = "g:" + sgId;
        Group superGroup = group(sgId, GroupTypeEnum.SUPER_GROUP, GroupStatusEnum.NORMAL, 3L);
        when(permission.canAccess("u1", convId)).thenReturn(true);
        when(groups.findById(sgId)).thenReturn(Optional.of(superGroup));
        when(epochs.findForUser("u1", List.of(sgId))).thenReturn(List.of(epoch(sgId, "u1", 2L, Long.MAX_VALUE)));
        when(syncPoints.find("u1", convId)).thenReturn(Optional.empty());
        when(history.findMaxPersistedSeq(eq(convId), anyList())).thenReturn(88L);

        ConversationSettingsMutationService mutation = new ConversationSettingsMutationService(
                views, logs, prefs, syncPoints, groups, epochs,
                stateStore, permission, tx, viewCache, history);

        mutation.deleteConversation("u1", convId);
        verify(syncPoints).updateDeletedSeq("u1", convId, 88L);

        // 热态与冷态均依赖异常 -> 必须抛 SERVICE_UNAVAILABLE 拒绝虚假成功
        when(stateStore.getConversationPublished(convId)).thenThrow(new RuntimeException("redis down"));
        when(history.findMaxPersistedSeq(eq(convId), anyList())).thenThrow(new RuntimeException("history down"));
        BusinessException ex = assertThrows(BusinessException.class,
                () -> mutation.deleteConversation("u1", convId));
        assertEquals(ErrorCode.SERVICE_UNAVAILABLE, ex.getErrorCode());
    }

    // ── P0-02: 逻辑删除重现后增量同步不得误发 DELETE ─────────────────────────

    @Test
    void incrementalSyncShouldEmitInsertForReappearedDeletedLogAndFallbackFullWhenUnreported() {
        UserConversationRepository views = mock(UserConversationRepository.class);
        ConversationVersionLogRepository logs = mock(ConversationVersionLogRepository.class);
        ConversationPermissionServiceImpl permission = mock(ConversationPermissionServiceImpl.class);
        ConversationViewCache viewCache = mock(ConversationViewCache.class);

        String reappeared = "s:u1:u2";
        String stillHidden = "s:u1:u3";
        String unrelated = "s:u1:u4";
        UserConversation v2 = conv("u1", reappeared, ChatType.PRIVATE.getCode(), "u2");
        UserConversation v3 = conv("u1", stillHidden, ChatType.PRIVATE.getCode(), "u3");
        UserConversation v4 = conv("u1", unrelated, ChatType.PRIVATE.getCode(), "u4");

        when(logs.findAnchor("u1")).thenReturn(Optional.of(new ConversationVersionAnchor("u1", "ep-1", 5L, 1000L)));
        when(logs.findEarliest("u1", "ep-1")).thenReturn(Optional.of(verLog("ep-1", 1L, reappeared, ConversationVersionOperation.INSERT)));
        when(logs.findAfter("u1", "ep-1", 3L, 200)).thenReturn(List.of(
                verLog("ep-1", 4L, reappeared, ConversationVersionOperation.DELETE),
                verLog("ep-1", 5L, stillHidden, ConversationVersionOperation.DELETE)));
        when(views.findByIds(eq("u1"), anyList())).thenReturn(List.of(v2, v3));
        when(viewCache.getConversationIdsHash("u1")).thenReturn(123L);
        when(viewCache.visibleIds(eq("u1"), anyList())).thenReturn(List.of(reappeared));
        when(viewCache.authorizedCopy("u1", reappeared, v2)).thenReturn(v2);
        when(viewCache.hasReappearedDeletedConversationNotIn(eq("u1"), eq(Set.of(reappeared)))).thenReturn(false);

        ConversationVersionSyncCoordinator coordinator = new ConversationVersionSyncCoordinator(
                views, logs, permission, viewCache, () -> 2000L, 5000L);

        ConversationIncrementalSyncResult res = coordinator.syncConversations("u1", "ep-1", 3L, 999L);
        assertFalse(res.isFull());
        assertEquals(List.of(reappeared), res.getInsert().stream().map(UserConversation::getConversationId).toList());
        assertEquals(List.of(stillHidden), res.getDelete());

        // 场景 2：客户端持 V=4 请求增量仅含 unrelated (V=5)，但 reappeared 未出现在 insert 中 -> 回退 full sync
        when(logs.findAfter("u1", "ep-1", 4L, 200)).thenReturn(List.of(
                verLog("ep-1", 5L, unrelated, ConversationVersionOperation.UPDATE)));
        when(views.findByIds(eq("u1"), anyList())).thenReturn(List.of(v4));
        when(views.findAll("u1")).thenReturn(List.of(v2, v4));
        when(viewCache.visibleIds(eq("u1"), anyList())).thenReturn(List.of(reappeared, unrelated));
        when(viewCache.authorizedCopy("u1", unrelated, v4)).thenReturn(v4);
        when(viewCache.hasReappearedDeletedConversationNotIn(eq("u1"), eq(Set.of()))).thenReturn(true);

        ConversationIncrementalSyncResult fallback = coordinator.syncConversations("u1", "ep-1", 4L, 123L);
        assertTrue(fallback.isFull(), "存在未上报的已重现曾删会话时必须回退全量同步");
        assertEquals(List.of(reappeared, unrelated),
                fallback.getInsert().stream().map(UserConversation::getConversationId).toList());
    }

    // ── P0-03: 调用侧按 50 条分片回源 ─────────────────────────────────────────

    @ParameterizedTest
    @ValueSource(ints = {49, 50, 51, 100, 200})
    void resolveBatchShouldChunkHistoryFallbackRequestsInBatchesOfFifty(int totalConversations) {
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        MessageHistoryQueryService history = mock(MessageHistoryQueryService.class);

        List<String> convIds = new ArrayList<>(totalConversations);
        for (int i = 0; i < totalConversations; i++) {
            convIds.add("s:u1:peer" + i);
        }
        when(stateStore.getConversationPublishedBatch(anyList())).thenReturn(Map.of());
        when(syncPoints.findByIds(eq("u1"), anyList())).thenReturn(List.of(
                syncPoint("u1", convIds.get(0), 0L, 0L, 0L, 5L)));

        List<Integer> observedBatchSizes = new ArrayList<>();
        when(history.findMaxPersistedSeqBatch(anyList())).thenAnswer(inv -> {
            List<SeqRangeRequest> batch = inv.getArgument(0);
            observedBatchSizes.add(batch.size());
            Map<String, Long> result = new LinkedHashMap<>();
            for (SeqRangeRequest req : batch) {
                int idx = Integer.parseInt(req.getConversationId().substring("s:u1:peer".length()));
                result.put(req.getConversationId(), (long) (idx + 10));
            }
            return result;
        });

        ConversationVisibilityResolver resolver = ConversationVisibilityResolver.basic(stateStore, syncPoints);
        Map<String, ConversationVisibilityResolver.VisibleConversationRange> resolved =
                resolver.resolveBatch("u1", convIds, history);

        assertEquals(totalConversations, resolved.size());
        for (int size : observedBatchSizes) {
            assertTrue(size <= 50, "每批不得超过 50 条，实际=" + size);
        }
        for (int i = 0; i < totalConversations; i++) {
            assertEquals(i + 10L, resolved.get(convIds.get(i)).publishedMaxSeq(),
                    "冷会话 maxSeq 不得被截断为 0: index=" + i);
        }
    }

    // ── P0-04 + 解散群一致授权 ────────────────────────────────────────────────

    @Test
    void dissolvedGroupMustFailClosedAndOpenEpochMustBeCappedAtSampledGroupVersion() {
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        GroupRepository groups = mock(GroupRepository.class);
        GroupMemberRepository members = mock(GroupMemberRepository.class);
        GroupMemberEpochRepository epochs = mock(GroupMemberEpochRepository.class);
        MessageHistoryQueryService history = mock(MessageHistoryQueryService.class);

        Group dismissed = group("gone", GroupTypeEnum.NORMAL_GROUP, GroupStatusEnum.DISBANDED, 5L);
        when(groups.findById("gone")).thenReturn(Optional.of(dismissed));
        when(groups.findByIds(anyList())).thenReturn(List.of(dismissed));
        when(epochs.findForUser(eq("u1"), anyList()))
                .thenReturn(List.of(epoch("gone", "u1", 1L, Long.MAX_VALUE)));

        ConversationVisibilityResolver resolver = new ConversationVisibilityResolver(
                stateStore, syncPoints, groups, members, epochs);

        assertFalse(resolver.resolveBatch("u1", List.of("g:gone"), history).get("g:gone").authorized());
        assertFalse(resolver.resolveAckWatermark("u1", "g:gone", history, false).authorized());
        assertFalse(resolver.resolveGroupReadAccess("u1", "g:gone").authorized());

        // 正常群采样版本为 4，开放 epoch [2, MAX) 必须封顶为 [2, 5)，排除并发退群产生的版本 5 消息
        Group normal = group("live", GroupTypeEnum.NORMAL_GROUP, GroupStatusEnum.NORMAL, 4L);
        when(groups.findById("live")).thenReturn(Optional.of(normal));
        when(groups.findByIds(anyList())).thenReturn(List.of(normal));
        when(epochs.findForUser(eq("u1"), anyList()))
                .thenReturn(List.of(epoch("live", "u1", 2L, Long.MAX_VALUE)));
        when(stateStore.getConversationPublished("g:live"))
                .thenReturn(new ConversationStateStore.PublishedProgress(99L, 5L));
        when(stateStore.getConversationPublishedBatch(anyList()))
                .thenReturn(Map.of("g:live", new ConversationStateStore.PublishedProgress(99L, 5L)));
        when(history.findMaxPersistedSeq(eq("g:live"), anyList())).thenReturn(40L);

        ConversationVisibilityResolver.GroupReadAccess access = resolver.resolveGroupReadAccess("u1", "g:live");
        assertTrue(access.authorized());
        assertEquals(List.of(new MemberVersionRange(2L, 5L)), access.ranges());

        ConversationVisibilityResolver.VisibleConversationRange batchRange =
                resolver.resolveBatch("u1", List.of("g:live"), history).get("g:live");
        assertEquals(List.of(new MemberVersionRange(2L, 5L)), batchRange.visibleVersionRanges());
        assertEquals(40L, batchRange.publishedMaxSeq(), "版本 5 热进度不得越权放行，必须回源封顶历史");

        ConversationVisibilityResolver.AckWatermark wm =
                resolver.resolveAckWatermark("u1", "g:live", history, false);
        assertTrue(wm.authorized());
        assertEquals(40L, wm.publishedMaxSeq());
    }

    // ── P1-02: setConversations 事务内复核逻辑隐藏 ─────────────────────────────

    @Test
    void setConversationsMustRecheckLogicalHiddenInsideTransaction() {
        UserConversationRepository views = mock(UserConversationRepository.class);
        ConversationVersionLogRepository logs = mock(ConversationVersionLogRepository.class);
        ConversationDeliveryPreferenceRepository prefs = mock(ConversationDeliveryPreferenceRepository.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        GroupRepository groups = mock(GroupRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ConversationPermissionServiceImpl permission = mock(ConversationPermissionServiceImpl.class);
        ConversationViewCache viewCache = mock(ConversationViewCache.class);
        PersistenceTransactionExecutor tx = Runnable::run;

        String convId = "s:u1:u2";
        UserConversation existing = conv("u1", convId, ChatType.PRIVATE.getCode(), "u2");
        when(permission.canAccess("u1", convId)).thenReturn(true);
        when(views.findOne("u1", convId)).thenReturn(existing);
        when(viewCache.authorizedCopy("u1", convId, existing)).thenReturn(existing);

        AtomicBoolean insideTx = new AtomicBoolean(false);
        when(viewCache.isLogicallyHidden("u1", convId)).thenAnswer(inv -> insideTx.get());
        PersistenceTransactionExecutor racingTx = action -> {
            insideTx.set(true);
            try {
                action.run();
            } finally {
                insideTx.set(false);
            }
        };

        ConversationSettingsMutationService mutation = new ConversationSettingsMutationService(
                views, logs, prefs, syncPoints, groups, null,
                stateStore, permission, racingTx, viewCache, null);

        SetConversationRequest req = new SetConversationRequest();
        req.setConversationId(convId);
        req.setPinned(true);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> mutation.setConversations(List.of("u1"), req));
        assertEquals(ErrorCode.CONVERSATION_ACCESS_DENIED, ex.getErrorCode());
        verify(views, never()).updateFields(any(), any(), any());
        verify(logs, never()).append(any(), any(), any());
    }

    // ── P1-03: 超级群合成视图服从逻辑隐藏 ─────────────────────────────────────

    @Test
    void syntheticSuperGroupViewMustRespectLogicalHiddenAcrossSyncEndpoints() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        GroupRepository groups = mock(GroupRepository.class);
        GroupMemberRepository members = mock(GroupMemberRepository.class);
        GroupMemberEpochRepository epochs = mock(GroupMemberEpochRepository.class);
        MessageHistoryQueryService history = mock(MessageHistoryQueryService.class);

        String sgId = "mega-del";
        String convId = "g:" + sgId;
        Group sg = group(sgId, GroupTypeEnum.SUPER_GROUP, GroupStatusEnum.NORMAL, 1L);
        when(conversationService.getConversation("u1", convId)).thenReturn(null);
        when(conversationService.getConversations("u1", List.of(convId))).thenReturn(List.of());
        when(conversationService.getAllConversations("u1")).thenReturn(List.of());
        when(groups.findById(sgId)).thenReturn(Optional.of(sg));
        when(groups.findByIds(anyList())).thenReturn(List.of(sg));
        when(members.existsByGroupAndUser(sgId, "u1")).thenReturn(true);
        when(members.findGroupIdsByUserId("u1")).thenReturn(List.of(sgId));
        when(epochs.findForUser(eq("u1"), anyList())).thenReturn(List.of(epoch(sgId, "u1", 1L, Long.MAX_VALUE)));
        when(syncPoints.findByIds(eq("u1"), anyList()))
                .thenReturn(List.of(syncPoint("u1", convId, 0L, 10L, 0L, 10L)));
        when(stateStore.getConversationPublished(convId))
                .thenReturn(new ConversationStateStore.PublishedProgress(10L, 1L));

        ConversationVisibilityResolver resolver = new ConversationVisibilityResolver(
                stateStore, syncPoints, groups, members, epochs);
        ConversationSyncServiceImpl syncService = new ConversationSyncServiceImpl(
                conversationService, stateStore, mock(ReadStateService.class), resolver);

        assertNull(resolver.resolveAuthorizedConversation(conversationService, "u1", convId, history));
        assertTrue(resolver.resolveVisibleConversationIds(conversationService, "u1", List.of(convId), history).isEmpty());
        assertTrue(resolver.resolveOrderedFullVisibleConversations(conversationService, "u1", history).isEmpty());
        assertTrue(syncService.getConversationMaxSeqs("u1", List.of(convId)).isEmpty());
        assertTrue(syncService.getConversationReadSnapshots("u1", List.of(convId)).isEmpty());
    }

    // ── P1-08: 已读水位合并持久下界 ───────────────────────────────────────────

    @Test
    void readSeqSnapshotShouldMergeMaxOfHotAndPersistedReadSeq() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);

        String c1 = "s:u1:u2";
        String c2 = "s:u1:u3";
        when(conversationService.getConversations("u1", List.of(c1, c2))).thenReturn(List.of(
                conv("u1", c1, ChatType.PRIVATE.getCode(), "u2"),
                conv("u1", c2, ChatType.PRIVATE.getCode(), "u3")));
        // c1 热态落后于持久态；c2 热态领先于持久态
        when(stateStore.getUserReadSeqBatch("u1", List.of(c1, c2))).thenReturn(Map.of(c1, 4L, c2, 12L));
        when(syncPoints.getReadSeqMap("u1", List.of(c1, c2))).thenReturn(Map.of(c1, 9L, c2, 7L));
        when(stateStore.getConversationPublishedBatch(List.of(c1, c2))).thenReturn(Map.of(
                c1, new ConversationStateStore.PublishedProgress(15L, 0L),
                c2, new ConversationStateStore.PublishedProgress(15L, 0L)));
        when(syncPoints.findByIds("u1", List.of(c1, c2))).thenReturn(List.of(
                syncPoint("u1", c1, 9L, 15L, 0L, -1L),
                syncPoint("u1", c2, 7L, 15L, 0L, -1L)));

        ConversationVisibilityResolver resolver = ConversationVisibilityResolver.basic(stateStore, syncPoints);
        ConversationSyncServiceImpl syncService = new ConversationSyncServiceImpl(
                conversationService, stateStore, mock(ReadStateService.class), resolver);

        Map<String, Long> batchRead = resolver.resolveReadSeqBatch("u1", List.of(c1, c2));
        assertEquals(9L, batchRead.get(c1));
        assertEquals(12L, batchRead.get(c2));

        Map<String, ConversationReadSnapshot> snapshots = syncService.getConversationReadSnapshots("u1", List.of(c1, c2));
        assertEquals(9L, snapshots.get(c1).getReadSeq());
        assertEquals(6L, snapshots.get(c1).getUnreadCount());
        assertEquals(12L, snapshots.get(c2).getReadSeq());
        assertEquals(3L, snapshots.get(c2).getUnreadCount());
    }

    private static Group group(String id, GroupTypeEnum type, GroupStatusEnum status, long membershipVersion) {
        Group g = new Group();
        g.setGroupId(id);
        g.setGroupType(type);
        g.setStatus(status);
        g.setMembershipVersion(membershipVersion);
        return g;
    }

    private static GroupMemberEpoch epoch(String groupId, String userId, long joined, long leftExclusive) {
        GroupMemberEpoch e = new GroupMemberEpoch();
        e.setGroupId(groupId);
        e.setUserId(userId);
        e.setJoinedVersion(joined);
        e.setLeftVersionExclusive(leftExclusive);
        return e;
    }

    private static UserConversation conv(String owner, String convId, int chatType, String targetId) {
        UserConversation uc = new UserConversation();
        uc.setOwnerUserId(owner);
        uc.setConversationId(convId);
        uc.setChatType(chatType);
        uc.setTargetId(targetId);
        return uc;
    }

    private static UserConversationSyncPoint syncPoint(
            String userId, String convId, long readSeq, long maxSeq, long minSeq, long deletedSeq) {
        UserConversationSyncPoint sp = new UserConversationSyncPoint();
        sp.setId(userId + ":" + convId);
        sp.setUserId(userId);
        sp.setConversationId(convId);
        sp.setReadSeq(readSeq);
        sp.setMaxSeq(maxSeq);
        sp.setMinSeq(minSeq);
        sp.setDeletedSeq(deletedSeq);
        return sp;
    }

    private static ConversationVersionLog verLog(
            String versionId, long version, String convId, ConversationVersionOperation op) {
        ConversationVersionLog log = new ConversationVersionLog();
        log.setVersionId(versionId);
        log.setVersion(version);
        log.setConversationId(convId);
        log.setOperation(op);
        return log;
    }
}
