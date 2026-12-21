package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.api.business.domain.ConversationVersionLog;
import com.cheeseocean.im.common.api.business.domain.FriendRequest;
import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.GroupMember;
import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.dto.conversation.ConversationIncrementalSyncResult;
import com.cheeseocean.im.common.api.dto.conversation.SetConversationRequest;
import com.cheeseocean.im.common.api.dto.user.UpdateUserInfoRequest;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.common.api.enums.HandleResultEnum;
import com.cheeseocean.im.common.core.business.repository.BlacklistRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationDeliveryPreferenceRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository.ConversationVersionAnchor;
import com.cheeseocean.im.common.core.business.repository.FriendRequestRepository;
import com.cheeseocean.im.common.core.business.repository.FriendshipRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.business.repository.UserRepository;
import com.cheeseocean.im.common.core.business.transaction.PersistenceTransactionExecutor;
import com.cheeseocean.im.common.core.cache.CacheRegion;
import com.cheeseocean.im.common.core.cache.CacheStore;
import com.cheeseocean.im.common.core.cache.PostCommitCacheInvalidator;
import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.postbook.service.friend.FriendRealtimeNotifier;
import com.cheeseocean.im.postbook.service.friend.FriendRelationServiceImpl;
import com.cheeseocean.im.postbook.service.group.GroupMembershipCommandServiceImpl;
import com.cheeseocean.im.postbook.service.group.GroupMembershipSnapshotInitializer;
import com.cheeseocean.im.postbook.service.group.GroupPermissionMetadataCache;
import com.cheeseocean.im.postbook.service.group.GroupRealtimeNotifier;
import com.cheeseocean.im.postbook.service.permission.ConversationPermissionServiceImpl;
import com.cheeseocean.im.postbook.service.permission.ConversationPermissionServiceTestFactory;
import com.cheeseocean.im.postbook.service.user.UserServiceImpl;
import org.junit.jupiter.api.Test;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * R15（同步版本与窗口）、R16（统一事务开关）、R17（提交后缓存补偿）业务层验收测试。
 *
 * @author xxxcrel
 */
class ConversationSyncAndTransactionTest {

    @Test
    void lateCommitGapWithinGraceShouldHoldAtContiguousPrefixThenDeliverAllOnceCommitted() {
        AtomicLong clock = new AtomicLong(100_000L);
        Fixture f = new Fixture(clock, 5_000L);

        // 锚点已推进到 6，但 writer A 的 v=5 延迟未提交，仅 v=6 已在 100ms 前可见。
        when(f.versionLogs.findAnchor("A")).thenReturn(Optional.of(new ConversationVersionAnchor("A", "epoch-1", 6L, 99_900L)));
        when(f.versionLogs.findEarliest("A", "epoch-1")).thenReturn(Optional.of(log("epoch-1", 1L, "s:A:B", ConversationVersionOperation.INSERT, 90_000L)));
        when(f.versionLogs.findAfter("A", "epoch-1", 4L, 200)).thenReturn(List.of(
                log("epoch-1", 6L, "s:A:C", ConversationVersionOperation.UPDATE, 99_900L)));
        when(f.views.findConversationIds("A")).thenReturn(List.of("s:A:B", "s:A:C"));

        ConversationIncrementalSyncResult duringGap = f.service.syncConversations("A", "epoch-1", 4L, 0L);

        assertFalse(duringGap.isFull());
        assertEquals("epoch-1", duringGap.getVersionId());
        assertEquals(4L, duringGap.getVersion(), "不得把客户端版本越过未提交的 v=5 跳到 6");
        assertTrue(duringGap.getInsert().isEmpty());
        assertTrue(duringGap.getUpdate().isEmpty());

        // writer A 提交 v=5 后，客户端继续以 v=4 同步，完整拿到 v=5 和 v=6。
        when(f.versionLogs.findAfter("A", "epoch-1", 4L, 200)).thenReturn(List.of(
                log("epoch-1", 5L, "s:A:B", ConversationVersionOperation.UPDATE, 99_800L),
                log("epoch-1", 6L, "s:A:C", ConversationVersionOperation.UPDATE, 99_900L)));
        when(f.views.findByIds(eq("A"), anyList())).thenReturn(List.of(
                view("A", "s:A:B", "B"),
                view("A", "s:A:C", "C")));

        ConversationIncrementalSyncResult recovered = f.service.syncConversations("A", "epoch-1", 4L, 0L);

        assertFalse(recovered.isFull());
        assertEquals(6L, recovered.getVersion());
        assertEquals(List.of("s:A:B", "s:A:C"),
                recovered.getUpdate().stream().map(UserConversation::getConversationId).toList());
    }

    @Test
    void tailLateCommitShouldStayAtVisibleContiguousHeadThenAdvanceWhenTailCommits() {
        AtomicLong clock = new AtomicLong(100_000L);
        Fixture f = new Fixture(clock, 5_000L);

        // 锚点已递增至 6（尾部写者尚未插入 v=6），仅 [4, 5] 可见。
        when(f.versionLogs.findAnchor("A")).thenReturn(Optional.of(new ConversationVersionAnchor("A", "epoch-1", 6L, 99_950L)));
        when(f.versionLogs.findEarliest("A", "epoch-1")).thenReturn(Optional.of(log("epoch-1", 1L, "s:A:B", ConversationVersionOperation.INSERT, 80_000L)));
        when(f.versionLogs.findAfter("A", "epoch-1", 3L, 200)).thenReturn(List.of(
                log("epoch-1", 4L, "s:A:B", ConversationVersionOperation.UPDATE, 99_000L),
                log("epoch-1", 5L, "s:A:C", ConversationVersionOperation.UPDATE, 99_500L)));
        when(f.views.findConversationIds("A")).thenReturn(List.of("s:A:B", "s:A:C"));
        when(f.views.findByIds(eq("A"), anyList())).thenReturn(List.of(view("A", "s:A:B", "B"), view("A", "s:A:C", "C")));

        ConversationIncrementalSyncResult partial = f.service.syncConversations("A", "epoch-1", 3L, 0L);

        assertFalse(partial.isFull());
        assertEquals(5L, partial.getVersion(), "尾部 v=6 尚未可见时只能推进到连续可见版本 5");
        assertEquals(2, partial.getUpdate().size());
    }

    @Test
    void permanentGapPastLateCommitGraceShouldForceFullSyncInsteadOfWedging() {
        AtomicLong clock = new AtomicLong(200_000L);
        Fixture f = new Fixture(clock, 5_000L);

        // v=5 永久缺失（如事务回滚），v=6 已在 100 秒前写入，远超宽限期。
        when(f.versionLogs.findAnchor("A")).thenReturn(Optional.of(new ConversationVersionAnchor("A", "epoch-1", 6L, 100_000L)));
        when(f.versionLogs.findEarliest("A", "epoch-1")).thenReturn(Optional.of(log("epoch-1", 1L, "s:A:B", ConversationVersionOperation.INSERT, 90_000L)));
        when(f.versionLogs.findAfter("A", "epoch-1", 4L, 200)).thenReturn(List.of(
                log("epoch-1", 6L, "s:A:C", ConversationVersionOperation.UPDATE, 100_000L)));
        when(f.versionLogs.findAfter("A", "epoch-1", 0L, 200)).thenReturn(List.of(
                log("epoch-1", 1L, "s:A:B", ConversationVersionOperation.INSERT, 90_000L),
                log("epoch-1", 6L, "s:A:C", ConversationVersionOperation.UPDATE, 100_000L)));
        when(f.views.findConversationIds("A")).thenReturn(List.of("s:A:B", "s:A:C"));
        when(f.views.findAll("A")).thenReturn(List.of(view("A", "s:A:B", "B"), view("A", "s:A:C", "C")));

        ConversationIncrementalSyncResult result = f.service.syncConversations("A", "epoch-1", 4L, 0L);

        assertTrue(result.isFull());
        assertEquals(6L, result.getVersion());
        assertEquals(2, result.getInsert().size());
    }

    @Test
    void fullSyncDuringActiveLateCommitShouldReturnSafeContiguousVersion() {
        AtomicLong clock = new AtomicLong(100_000L);
        Fixture f = new Fixture(clock, 5_000L);

        // 首次全量同步时 v=5 正在晚提交而 v=6 刚可见：全量返回的水位停在 4，确保 v=5 提交后下轮增量可补拉。
        when(f.versionLogs.findAnchor("A")).thenReturn(Optional.of(new ConversationVersionAnchor("A", "epoch-1", 6L, 99_900L)));
        when(f.versionLogs.findEarliest("A", "epoch-1")).thenReturn(Optional.of(log("epoch-1", 1L, "s:A:B", ConversationVersionOperation.INSERT, 80_000L)));
        when(f.versionLogs.findAfter("A", "epoch-1", 0L, 200)).thenReturn(List.of(
                log("epoch-1", 1L, "s:A:B", ConversationVersionOperation.INSERT, 80_000L),
                log("epoch-1", 2L, "s:A:B", ConversationVersionOperation.UPDATE, 81_000L),
                log("epoch-1", 3L, "s:A:B", ConversationVersionOperation.UPDATE, 82_000L),
                log("epoch-1", 4L, "s:A:B", ConversationVersionOperation.UPDATE, 83_000L),
                log("epoch-1", 6L, "s:A:C", ConversationVersionOperation.UPDATE, 99_900L)));
        when(f.views.findConversationIds("A")).thenReturn(List.of("s:A:B"));
        when(f.views.findAll("A")).thenReturn(List.of(view("A", "s:A:B", "B")));

        ConversationIncrementalSyncResult full = f.service.syncConversations("A", null, 0L, 0L);

        assertTrue(full.isFull());
        assertEquals("epoch-1", full.getVersionId());
        assertEquals(4L, full.getVersion());
    }

    @Test
    void ttlExpirationVersionAheadAndIdHashMismatchShouldForceFullSync() {
        AtomicLong clock = new AtomicLong(200_000L);
        Fixture f = new Fixture(clock, 5_000L);
        when(f.views.findConversationIds("A")).thenReturn(List.of("s:A:B"));
        when(f.views.findAll("A")).thenReturn(List.of(view("A", "s:A:B", "B")));
        long expectedHash = f.service.getConversationIdsHash("A");

        // 1) 部分日志 TTL 过期：earliest=10, client=5 -> 强制全量。
        when(f.versionLogs.findAnchor("A")).thenReturn(Optional.of(new ConversationVersionAnchor("A", "epoch-1", 15L, 50_000L)));
        when(f.versionLogs.findEarliest("A", "epoch-1")).thenReturn(Optional.of(log("epoch-1", 10L, "s:A:B", ConversationVersionOperation.UPDATE, 40_000L)));
        when(f.versionLogs.findAfter("A", "epoch-1", 0L, 200)).thenReturn(List.of(
                log("epoch-1", 10L, "s:A:B", ConversationVersionOperation.UPDATE, 40_000L),
                log("epoch-1", 15L, "s:A:B", ConversationVersionOperation.UPDATE, 50_000L)));

        ConversationIncrementalSyncResult partialTtl = f.service.syncConversations("A", "epoch-1", 5L, expectedHash);
        assertTrue(partialTtl.isFull());
        assertEquals(15L, partialTtl.getVersion());

        // 2) 全部日志 TTL 过期但 cursor 锚点仍在 -> 强制全量并返回稳定锚点 (epoch-1, 15)。
        when(f.versionLogs.findEarliest("A", "epoch-1")).thenReturn(Optional.empty());
        ConversationIncrementalSyncResult fullTtl = f.service.syncConversations("A", "epoch-1", 10L, expectedHash);
        assertTrue(fullTtl.isFull());
        assertEquals("epoch-1", fullTtl.getVersionId());
        assertEquals(15L, fullTtl.getVersion());

        // 3) 客户端版本超前（16 > 15）或负数 -> 强制全量。
        assertTrue(f.service.syncConversations("A", "epoch-1", 16L, expectedHash).isFull());
        assertTrue(f.service.syncConversations("A", "epoch-1", -1L, expectedHash).isFull());

        // 4) 客户端版本已追平但 idHash 不符（例如隐式退群造成列表漂移）-> 强制全量。
        ConversationIncrementalSyncResult drifted = f.service.syncConversations("A", "epoch-1", 15L, expectedHash ^ 0xFFL);
        assertTrue(drifted.isFull());
        assertEquals(15L, drifted.getVersion());

        // 5) 版本与 idHash 均一致 -> 返回空增量。
        ConversationIncrementalSyncResult upToDate = f.service.syncConversations("A", "epoch-1", 15L, expectedHash);
        assertFalse(upToDate.isFull());
        assertEquals(15L, upToDate.getVersion());
    }

    @Test
    void conversationWritesShouldHaveNoTransactionalAnnotationAndSkipCacheEvictionOnTxAbort() {
        for (Class<?> type : List.of(ConversationServiceImpl.class, ConversationSettingsMutationService.class)) {
            for (Method method : type.getDeclaredMethods()) {
                for (Annotation annotation : method.getAnnotations()) {
                    assertFalse(annotation.annotationType().getName().endsWith(".Transactional"),
                            type.getSimpleName() + " 不得使用 @Transactional 旁路统一事务开关: " + method.getName());
                }
            }
        }

        AtomicLong clock = new AtomicLong(1_000L);
        AtomicInteger txInvocations = new AtomicInteger();
        PersistenceTransactionExecutor trackingTx = action -> {
            txInvocations.incrementAndGet();
            action.run();
        };
        Fixture f = new Fixture(clock, 5_000L, trackingTx);

        // 正常执行时所有 4 个写路径走 PersistenceTransactionExecutor。
        UserConversation existing = view("A", "s:A:B", "B");
        when(f.views.findOne("A", "s:A:B")).thenReturn(existing);
        SetConversationRequest req = new SetConversationRequest();
        req.setConversationId("s:A:B");
        req.setPinned(true);
        f.service.setConversations(List.of("A"), req);
        assertEquals(1, txInvocations.get());

        // 事务内第二步写失败抛出异常时，提交后缓存失效绝不能执行。
        doThrow(new IllegalStateException("version log failed"))
                .when(f.versionLogs).append("A", "s:A:B", ConversationVersionOperation.DELETE);
        assertThrows(IllegalStateException.class, () -> f.service.deleteConversation("A", "s:A:B"));
        assertEquals(2, txInvocations.get());
        verify(f.pinnedCache, times(1)).evict("A");
    }

    @Test
    void postCommitFirstCacheRegionFailureShouldIsolateEvictionsAndRecoverViaRetryWithoutThrowing() {
        AtomicLong clock = new AtomicLong(10_000L);
        Fixture f = new Fixture(clock, 5_000L);

        UserConversation existing = view("A", "s:A:B", "B");
        when(f.views.findOne("A", "s:A:B")).thenReturn(existing);

        AtomicBoolean detailHealthy = new AtomicBoolean(false);
        doAnswer(inv -> {
            if (!detailHealthy.get()) {
                throw new RuntimeException("redis timeout on detail cache");
            }
            return null;
        }).when(f.detailCache).evict(anyString());

        SetConversationRequest req = new SetConversationRequest();
        req.setConversationId("s:A:B");
        req.setPinned(true);
        req.setRecvMsgOpt(1);

        // DB 已提交，首个缓存区域失败不能向外抛错（避免假装回滚），其余 4 个区域必须继续失效。
        assertDoesNotThrow(() -> f.service.setConversations(List.of("A"), req));
        verify(f.idsCache).evict("A");
        verify(f.pinnedCache).evict("A");
        verify(f.notNotifyCache).evict("A");
        verify(f.notReceiveCache).evict("s:A:B");
        assertEquals(1, f.invalidator.pendingCount());

        // Redis 恢复后补偿重试成功清零，且不再重做 DB 写入。
        detailHealthy.set(true);
        clock.set(10_500L);
        assertEquals(1, f.invalidator.drainDue());
        assertEquals(0, f.invalidator.pendingCount());
        verify(f.views, times(1)).updateFields(eq("A"), eq("s:A:B"), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void friendGroupAndUserServicesShouldIsolateCacheEvictionFailuresAfterCommit() {
        AtomicLong clock = new AtomicLong(50_000L);
        try (PostCommitCacheInvalidator invalidator = new PostCommitCacheInvalidator(
                32, 3, 500L, 2_000L, clock::get, false)) {
            // 1) FriendRelationServiceImpl
            CacheStore friendStore = mock(CacheStore.class);
            CacheRegion<Object> friendDetail = namedRegion("business:friend:detail:");
            CacheRegion<Object> friendList = namedRegion("business:friend:list:");
            CacheRegion<Object> incoming = namedRegion("business:friend:incoming:");
            CacheRegion<Object> outgoing = namedRegion("business:friend:outgoing:");
            when(friendStore.region(eq("business:friend:detail:"), any(Class.class), any(Duration.class)))
                    .thenReturn((CacheRegion) friendDetail);
            when(friendStore.listRegion(eq("business:friend:list:"), any(Class.class), any(Duration.class)))
                    .thenReturn((CacheRegion) friendList);
            when(friendStore.listRegion(eq("business:friend:incoming:"), any(Class.class), any(Duration.class)))
                    .thenReturn((CacheRegion) incoming);
            when(friendStore.listRegion(eq("business:friend:outgoing:"), any(Class.class), any(Duration.class)))
                    .thenReturn((CacheRegion) outgoing);
            doThrow(new RuntimeException("redis down")).when(friendList).evictAll(anyCollection());

            FriendRequestRepository reqRepo = mock(FriendRequestRepository.class);
            FriendRequest pending = new FriendRequest();
            pending.setFromUserId("u2");
            pending.setToUserId("u1");
            pending.setHandleResult(HandleResultEnum.PENDING);
            when(reqRepo.find("u2", "u1")).thenReturn(pending);

            FriendRelationServiceImpl friendService = new FriendRelationServiceImpl(
                    mock(FriendshipRepository.class), reqRepo, mock(BlacklistRepository.class),
                    mock(FriendRealtimeNotifier.class), Runnable::run, friendStore, invalidator,
                    5_000L, 100_000);
            assertDoesNotThrow(() -> friendService.acceptFriendRequest("u1", "u2"));
            verify(friendDetail).evictAll(anyCollection());
            verify(incoming).evict("u1");
            verify(outgoing).evict("u2");
            assertEquals(2, invalidator.pendingCount());

            // 2) GroupMembershipCommandServiceImpl + GroupPermissionMetadataCache
            CacheStore groupStore = mock(CacheStore.class);
            CacheRegion<Object> groupMeta = namedRegion("group:send-metadata:v1:");
            when(groupStore.region(eq("group:send-metadata:v1:"), any(Class.class), any(Duration.class)))
                    .thenReturn((CacheRegion) groupMeta);
            doThrow(new RuntimeException("redis down")).when(groupMeta).evict("g1");

            GroupRepository groupRepo = mock(GroupRepository.class);
            Group group = new Group();
            group.setGroupId("g1");
            group.setMembershipVersion(1L);
            when(groupRepo.findById("g1")).thenReturn(Optional.of(group));
            when(groupRepo.incrementMembershipVersion("g1")).thenReturn(2L);
            GroupMemberRepository memberRepo = mock(GroupMemberRepository.class);
            when(memberRepo.find(eq("g1"), anyList())).thenReturn(List.of());
            GroupMembershipSnapshotInitializer initializer = mock(GroupMembershipSnapshotInitializer.class);
            when(initializer.ensureInitialized(group)).thenReturn(1L);

            GroupMembershipCommandServiceImpl groupService = new GroupMembershipCommandServiceImpl(
                    groupRepo,
                    memberRepo,
                    mock(GroupMemberEpochRepository.class),
                    initializer,
                    Runnable::run,
                    new GroupPermissionMetadataCache(groupStore, invalidator),
                    mock(ConversationSettingsMutationService.class),
                    mock(ConversationViewCache.class),
                    mock(GroupRealtimeNotifier.class),
                    500);
            GroupMember added = new GroupMember();
            added.setGroupId("g1");
            added.setUserId("u3");
            assertDoesNotThrow(() -> groupService.addMembers("g1", List.of(added)));
            assertEquals(3, invalidator.pendingCount());

            // 3) UserServiceImpl
            CacheStore userStore = mock(CacheStore.class);
            CacheRegion<Object> userInfo = namedRegion(RedisKeys.USER_INFO_PREFIX);
            CacheRegion<Object> userOpt = namedRegion(RedisKeys.USER_RECEIVE_OPTIONS_PREFIX);
            when(userStore.region(eq(RedisKeys.USER_INFO_PREFIX),
                    any(Class.class), any(Duration.class)))
                    .thenReturn((CacheRegion) userInfo);
            when(userStore.region(eq(RedisKeys.USER_RECEIVE_OPTIONS_PREFIX),
                    any(Class.class), any(Duration.class)))
                    .thenReturn((CacheRegion) userOpt);
            doThrow(new RuntimeException("redis down")).when(userInfo).evict("u1");

            UserServiceImpl userService = new UserServiceImpl(mock(UserRepository.class), userStore, invalidator);
            UpdateUserInfoRequest updateReq = new UpdateUserInfoRequest();
            updateReq.setNickname("alice");
            assertDoesNotThrow(() -> userService.updateUserInfo("u1", updateReq));
            assertEquals(4, invalidator.pendingCount());
        }
    }

    @SuppressWarnings("unchecked")
    private static CacheRegion<Object> namedRegion(String name) {
        CacheRegion<Object> region = mock(CacheRegion.class);
        when(region.name()).thenReturn(name);
        return region;
    }

    private static ConversationVersionLog log(
            String versionId, long version, String conversationId,
            ConversationVersionOperation op, long createdAt) {
        ConversationVersionLog log = new ConversationVersionLog();
        log.setOwnerUserId("A");
        log.setVersionId(versionId);
        log.setVersion(version);
        log.setConversationId(conversationId);
        log.setOperation(op);
        log.setCreatedAt(createdAt);
        return log;
    }

    private static UserConversation view(String owner, String conversationId, String targetId) {
        UserConversation c = new UserConversation();
        c.setOwnerUserId(owner);
        c.setConversationId(conversationId);
        c.setChatType(ChatType.PRIVATE.getCode());
        c.setTargetId(targetId);
        return c;
    }

    private static final class Fixture {
        final UserConversationRepository               views        = mock(UserConversationRepository.class);
        final ConversationVersionLogRepository         versionLogs  = mock(ConversationVersionLogRepository.class);
        final ConversationDeliveryPreferenceRepository preferences  = mock(ConversationDeliveryPreferenceRepository.class);
        final GroupMemberRepository                    groupMembers = mock(GroupMemberRepository.class);
        final CacheRegion<UserConversation>            detailCache;
        final CacheRegion<List<String>>                idsCache;
        final CacheRegion<List<String>>                pinnedCache;
        final CacheRegion<List<String>>                notNotifyCache;
        final CacheRegion<List<String>>                notReceiveCache;
        final PostCommitCacheInvalidator               invalidator;
        final ConversationServiceImpl                  service;

        Fixture(AtomicLong clock, long lateCommitGraceMillis) {
            this(clock, lateCommitGraceMillis, Runnable::run);
        }

        @SuppressWarnings("unchecked")
        Fixture(AtomicLong clock, long lateCommitGraceMillis, PersistenceTransactionExecutor tx) {
            CacheStore cacheStore = mock(CacheStore.class);
            this.detailCache = (CacheRegion<UserConversation>) (CacheRegion<?>) namedRegion("im:conv:detail:");
            this.idsCache = (CacheRegion<List<String>>) (CacheRegion<?>) namedRegion("im:conv:ids:");
            this.pinnedCache = (CacheRegion<List<String>>) (CacheRegion<?>) namedRegion("im:conv:pinned:");
            this.notNotifyCache = (CacheRegion<List<String>>) (CacheRegion<?>) namedRegion("im:conv:not_notify:");
            this.notReceiveCache = (CacheRegion<List<String>>) (CacheRegion<?>) namedRegion("im:conv:not_receive:v2:");
            when(cacheStore.region(eq("im:conv:detail:"), eq(UserConversation.class), any(Duration.class)))
                    .thenReturn(detailCache);
            when(cacheStore.listRegion(eq("im:conv:ids:"), eq(String.class), any(Duration.class)))
                    .thenReturn(idsCache);
            when(cacheStore.listRegion(eq("im:conv:pinned:"), eq(String.class), any(Duration.class)))
                    .thenReturn(pinnedCache);
            when(cacheStore.listRegion(eq("im:conv:not_notify:"), eq(String.class), any(Duration.class)))
                    .thenReturn(notNotifyCache);
            when(cacheStore.listRegion(eq("im:conv:not_receive:v2:"), eq(String.class), any(Duration.class)))
                    .thenReturn(notReceiveCache);

            this.invalidator = new PostCommitCacheInvalidator(32, 3, 500L, 2_000L, clock::get, false);
            ConversationPermissionServiceImpl permission =
                    ConversationPermissionServiceTestFactory.create(groupMembers);
            UserConversationSyncPointRepository repairPoints = mock(UserConversationSyncPointRepository.class);
            when(repairPoints.findViewRepairCheckpoint(anyString())).thenReturn(
                    new UserConversationSyncPointRepository.ViewRepairCheckpoint(0L, null, 0L));
            this.service = ConversationServiceTestFactory.create(
                    views,
                    versionLogs,
                    preferences,
                    repairPoints,
                    mock(GroupRepository.class),
                    mock(ConversationStateStore.class),
                    cacheStore,
                    permission,
                    tx,
                    invalidator,
                    clock::get,
                    lateCommitGraceMillis);
        }
    }
}
