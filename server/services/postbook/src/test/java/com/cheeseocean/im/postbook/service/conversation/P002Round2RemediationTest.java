package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.api.business.domain.ConversationVersionLog;
import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.GroupMember;
import com.cheeseocean.im.common.api.business.domain.GroupMemberEpoch;
import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dto.conversation.ConversationIncrementalSyncResult;
import com.cheeseocean.im.common.api.dto.conversation.EnsureSingleConversationRequest;
import com.cheeseocean.im.common.api.dto.conversation.SetConversationRequest;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.common.api.enums.GroupMemberRoleEnum;
import com.cheeseocean.im.common.api.enums.GroupStatusEnum;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.api.group.GroupMembershipChangeResult;
import com.cheeseocean.im.common.core.business.repository.ConversationDeliveryPreferenceRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository.ConversationKey;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.business.transaction.PersistenceTransactionExecutor;
import com.cheeseocean.im.common.core.cache.CacheRegion;
import com.cheeseocean.im.common.core.cache.CacheStore;
import com.cheeseocean.im.common.core.cache.PostCommitCacheInvalidator;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.postbook.service.group.GroupMembershipCommandServiceImpl;
import com.cheeseocean.im.postbook.service.group.GroupMembershipSnapshotInitializer;
import com.cheeseocean.im.postbook.service.group.GroupPermissionMetadataCache;
import com.cheeseocean.im.postbook.service.group.GroupRealtimeNotifier;
import com.cheeseocean.im.postbook.service.permission.ConversationPermissionServiceImpl;
import com.cheeseocean.im.postbook.service.permission.ConversationPermissionServiceTestFactory;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P0-02 第二轮专项整改全量回归：覆盖 D1 群成员事务收敛、D2 deleted_seq 删除边界、
 * D3 R01–R10 Redis 故障探针与同步自愈、D6 首次上线接口收敛。
 *
 * @author xxxcrel
 */
class P002Round2RemediationTest {

    @Test
    void s01StableTailMustRecoverAcrossSilentSyncRequests() {
        TestEnv env = new TestEnv();
        for (int i = 0; i < 601; i++) {
            env.syncPoints.updateMaxSeq("audit", "g:denied_%04d".formatted(i), 10L);
        }
        env.syncPoints.updateMaxSeq("audit", "s:audit:peer", 10L);
        for (int i = 0; i < 4; i++) {
            env.conversationService.syncConversations("audit", "", 0L, 0L);
        }
        assertNotNull(env.convRepo.findOne("audit", "s:audit:peer"));
        assertEquals(1, env.versionLogs.count("audit", "s:audit:peer", ConversationVersionOperation.INSERT));
    }

    @Test
    void s01BoundaryPrefixesAndAllFilteredPagesMustAdvanceWithinBudget() {
        for (int denied : List.of(199, 200, 201, 801)) {
            TestEnv env = new TestEnv();
            for (int i = 0; i < denied; i++) {
                env.syncPoints.updateMaxSeq("audit", "g:denied_%04d".formatted(i), 10L);
            }
            env.syncPoints.updateMaxSeq("audit", "s:audit:peer", 10L);
            for (int request = 0; request < 4; request++) {
                int before = env.syncPoints.scanCount.get();
                int writes = env.syncPoints.checkpointWrites.get();
                env.conversationService.syncConversations("audit", "", 0L, 0L);
                assertTrue(env.syncPoints.scanCount.get() - before <= 400);
                assertTrue(env.syncPoints.checkpointWrites.get() - writes <= 1);
            }
            assertNotNull(env.convRepo.findOne("audit", "s:audit:peer"), "prefix=" + denied);
            assertNull(env.convRepo.findOne("audit", "g:denied_0000"));
        }
    }

    @Test
    void s01RepairQuotaMustResumeAtLastActuallyProcessedKey() {
        TestEnv env = new TestEnv();
        for (int i = 0; i < 450; i++) {
            env.syncPoints.updateMaxSeq("audit", "s:audit:p%04d".formatted(i), 10L);
        }
        for (int request = 1; request <= 3; request++) {
            env.conversationService.syncConversations("audit", "", 0L, 0L);
            assertEquals(Math.min(450, request * 200), env.convRepo.store.size());
        }
        env.conversationService.syncConversations("audit", "", 0L, 0L);
        assertEquals(450, env.convRepo.store.size());
        assertEquals(1, env.versionLogs.count("audit", "s:audit:p0449", ConversationVersionOperation.INSERT));
    }

    @Test
    void s01WrapMustDiscoverInsertBeforeCursorAndExistingViewsMustNotBlock() {
        TestEnv env = new TestEnv();
        for (int i = 0; i < 450; i++) {
            env.syncPoints.updateMaxSeq("audit", "s:audit:p%04d".formatted(i), 10L);
        }
        env.conversationService.syncConversations("audit", "", 0L, 0L);
        env.syncPoints.updateMaxSeq("audit", "s:aaa:audit", 10L);
        for (int i = 0; i < 5; i++) {
            env.conversationService.syncConversations("audit", "", 0L, 0L);
        }
        assertNotNull(env.convRepo.findOne("audit", "s:aaa:audit"));
        assertEquals(1, env.versionLogs.count("audit", "s:aaa:audit", ConversationVersionOperation.INSERT));
    }

    @Test
    void s01SmallIdleSweepMustAvoidCheckpointWritesAndRespectDeletedAndClearedFloors() {
        TestEnv env = new TestEnv();
        env.syncPoints.updateDeletedSeq("audit", "s:audit:deleted", 10L);
        env.syncPoints.updateMaxSeq("audit", "s:audit:deleted", 10L);
        env.syncPoints.updateMinSeq("audit", "s:audit:cleared", 10L);
        env.syncPoints.updateMaxSeq("audit", "s:audit:cleared", 10L);
        env.stateStore.setUserMaxSeq("audit", "s:audit:cleared", 11L);
        env.syncPoints.updateDeletedSeq("audit", "s:audit:hot", 10L);
        env.stateStore.setUserMaxSeq("audit", "s:audit:hot", 11L);
        for (int i = 0; i < 3; i++) {
            env.conversationService.syncConversations("audit", "", 0L, 0L);
        }
        assertNull(env.convRepo.findOne("audit", "s:audit:deleted"));
        assertNull(env.convRepo.findOne("audit", "s:audit:cleared"));
        assertNotNull(env.convRepo.findOne("audit", "s:audit:hot"));
        assertEquals(0, env.syncPoints.checkpointWrites.get());
    }

    @Test
    void s01FailedRepairMustNotAdvanceAndRetryMustAppendOneVersion() {
        TestEnv env = new TestEnv();
        for (int i = 0; i < 401; i++) {
            env.syncPoints.updateMaxSeq("audit", "s:audit:p%04d".formatted(i), 10L);
        }
        env.versionLogs.failNextAppendBatch.set(true);
        assertThrows(IllegalStateException.class,
                () -> env.conversationService.syncConversations("audit", "", 0L, 0L));
        assertEquals(0L, env.syncPoints.findViewRepairCheckpoint("audit").revision());
        assertTrue(env.convRepo.store.isEmpty());
        for (int i = 0; i < 3; i++) {
            env.conversationService.syncConversations("audit", "", 0L, 0L);
        }
        assertEquals(401, env.convRepo.store.size());
        assertEquals(1, env.versionLogs.count("audit", "s:audit:p0000", ConversationVersionOperation.INSERT));
    }

    @Test
    void s01StaleCrossInstanceCompletionMustNotOverwriteAdvancedCheckpoint() {
        TestEnv env = new TestEnv();
        for (int i = 0; i < 801; i++) {
            env.syncPoints.updateMaxSeq("audit", "g:denied_%04d".formatted(i), 10L);
        }
        env.syncPoints.updateMaxSeq("audit", "s:audit:peer", 10L);
        ConversationSettingsMutationService siblingMutation = new ConversationSettingsMutationService(
                env.convRepo, env.versionLogs, env.deliveryPrefRepo, env.syncPoints, env.groupRepo,
                env.stateStore, env.permissionService, env.txExecutor, env.viewCache);
        ConversationServiceImpl sibling = new ConversationServiceImpl(
                env.viewCache, siblingMutation, env.convRepo, env.versionLogs, env.permissionService);
        env.syncPoints.beforeCheckpointCas = () -> {
            env.syncPoints.beforeCheckpointCas = null;
            sibling.syncConversations("audit", "", 0L, 0L);
            sibling.syncConversations("audit", "", 0L, 0L);
        };
        env.conversationService.syncConversations("audit", "", 0L, 0L);
        assertEquals("g:denied_0799", env.syncPoints.findViewRepairCheckpoint("audit").afterConversationId());
        assertEquals(2L, env.syncPoints.findViewRepairCheckpoint("audit").revision());
        env.conversationService.syncConversations("audit", "", 0L, 0L);
        assertNotNull(env.convRepo.findOne("audit", "s:audit:peer"));
    }

    @Test
    void s01HotReadFailureMustRetainCursorForRetry() {
        TestEnv env = new TestEnv();
        for (int i = 0; i < 401; i++) {
            env.syncPoints.updateDeletedSeq("audit", "s:audit:p%04d".formatted(i), 10L);
        }
        env.stateStore.failHotBatch = true;
        assertThrows(IllegalStateException.class,
                () -> env.conversationService.syncConversations("audit", "", 0L, 0L));
        assertEquals(0L, env.syncPoints.findViewRepairCheckpoint("audit").revision());
        env.stateStore.failHotBatch = false;
        env.stateStore.setUserMaxSeq("audit", "s:audit:p0400", 11L);
        for (int i = 0; i < 3; i++) {
            env.conversationService.syncConversations("audit", "", 0L, 0L);
        }
        assertNotNull(env.convRepo.findOne("audit", "s:audit:p0400"));
    }

    @Test
    void s01ConcurrentClearMustBeRecheckedInsideRepairTransaction() {
        TestEnv env = new TestEnv();
        env.syncPoints.updateMaxSeq("audit", "s:audit:peer", 11L);
        env.syncPoints.onBeforeLockByKeys = () -> {
            env.syncPoints.onBeforeLockByKeys = null;
            env.syncPoints.updateMinSeq("audit", "s:audit:peer", 11L);
        };
        env.conversationService.syncConversations("audit", "", 0L, 0L);
        assertNull(env.convRepo.findOne("audit", "s:audit:peer"));
        env.syncPoints.updateMaxSeq("audit", "s:audit:peer", 12L);
        env.conversationService.syncConversations("audit", "", 0L, 0L);
        assertNotNull(env.convRepo.findOne("audit", "s:audit:peer"));
        assertEquals(1, env.versionLogs.count("audit", "s:audit:peer", ConversationVersionOperation.INSERT));
    }

    @Test
    void s01CheckpointFailureAfterCommittedRepairMustReplayWithoutDuplicateLogs() {
        TestEnv env = new TestEnv();
        for (int i = 0; i < 201; i++) {
            env.syncPoints.updateMaxSeq("audit", "s:audit:p%04d".formatted(i), 10L);
        }
        env.syncPoints.beforeCheckpointCas = () -> {
            env.syncPoints.beforeCheckpointCas = null;
            throw new IllegalStateException("checkpoint write failed");
        };
        assertThrows(IllegalStateException.class,
                () -> env.conversationService.syncConversations("audit", "", 0L, 0L));
        assertEquals(200, env.convRepo.store.size());
        assertEquals(0L, env.syncPoints.findViewRepairCheckpoint("audit").revision());
        env.conversationService.syncConversations("audit", "", 0L, 0L);
        assertEquals(201, env.convRepo.store.size());
        assertEquals(1, env.versionLogs.count("audit", "s:audit:p0000", ConversationVersionOperation.INSERT));
    }

    // ======================== D2：deleted_seq 删除边界 ========================

    @Test
    void d2MaxSeq101DeletedSeq0MissingViewTrigger101MustRecreate() {
        TestEnv env = new TestEnv();
        env.syncPoints.updateMaxSeq("u2", "s:u1:u2", 101L);
        assertEquals(0L, env.syncPoints.getDeletedSeq("u2", "s:u1:u2"));
        assertNull(env.convRepo.findOne("u2", "s:u1:u2"));

        Set<String> confirmed = env.conversationService.ensureSingleChatConversations(
                List.of(singleReq("u1", "u2", "s:u1:u2", 101L)));

        assertEquals(Set.of("s:u1:u2"), confirmed);
        assertNotNull(env.convRepo.findOne("u1", "s:u1:u2"));
        assertNotNull(env.convRepo.findOne("u2", "s:u1:u2"));
        assertEquals(1, env.versionLogs.count("u2", "s:u1:u2", ConversationVersionOperation.INSERT));
    }

    @Test
    void d2DeletedSeq101BlocksTrigger100And101AndAllows102() {
        TestEnv env = new TestEnv();
        env.conversationService.ensureSingleChatConversations(List.of(singleReq("u1", "u2", "s:u1:u2", 101L)));
        env.syncPoints.updateMaxSeq("u2", "s:u1:u2", 101L);
        env.stateStore.setUserMaxSeq("u2", "s:u1:u2", 101L);

        env.conversationService.deleteConversation("u2", "s:u1:u2");
        assertNull(env.convRepo.findOne("u2", "s:u1:u2"));
        assertEquals(101L, env.syncPoints.getDeletedSeq("u2", "s:u1:u2"));
        assertEquals(101L, env.syncPoints.getMaxSeq("u2", "s:u1:u2"));

        Set<String> blocked100 = env.conversationService.ensureSingleChatConversations(
                List.of(singleReq("u1", "u2", "s:u1:u2", 100L)));
        Set<String> blocked101 = env.conversationService.ensureSingleChatConversations(
                List.of(singleReq("u1", "u2", "s:u1:u2", 101L)));
        assertFalse(blocked100.contains("s:u1:u2"));
        assertFalse(blocked101.contains("s:u1:u2"));
        assertNull(env.convRepo.findOne("u2", "s:u1:u2"));
        assertEquals(1, env.versionLogs.count("u2", "s:u1:u2", ConversationVersionOperation.INSERT));

        Set<String> recreated102 = env.conversationService.ensureSingleChatConversations(
                List.of(singleReq("u1", "u2", "s:u1:u2", 102L)));
        assertEquals(Set.of("s:u1:u2"), recreated102);
        assertNotNull(env.convRepo.findOne("u2", "s:u1:u2"));
        assertEquals(2, env.versionLogs.count("u2", "s:u1:u2", ConversationVersionOperation.INSERT));
    }

    @Test
    void d2GlobalConvMaxSeq102MustNotPolluteUserDeleteBoundary101() {
        TestEnv env = new TestEnv();
        env.createNormalGroup("crew", "u1", List.of("u1", "u2"));
        env.syncPoints.updateMaxSeq("u2", "g:crew", 101L);
        env.stateStore.setUserMaxSeq("u2", "g:crew", 101L);
        env.stateStore.setConversationMaxSeq("g:crew", 102L);

        env.conversationService.deleteConversation("u2", "g:crew");
        assertEquals(101L, env.syncPoints.getDeletedSeq("u2", "g:crew"));
        assertEquals(101L, env.syncPoints.getMaxSeq("u2", "g:crew"));

        boolean allReady = env.conversationService.ensureGroupChatConversations(
                "crew", "g:crew", List.of("u1", "u2"), 102L);
        assertTrue(allReady);
        assertNotNull(env.convRepo.findOne("u2", "g:crew"));
    }

    @Test
    void d2AsyncMaxSeqFlushAfterDeleteMustNotOverwriteDeletedSeq() {
        TestEnv env = new TestEnv();
        env.conversationService.ensureSingleChatConversations(List.of(singleReq("u1", "u2", "s:u1:u2", 101L)));
        env.stateStore.setUserMaxSeq("u2", "s:u1:u2", 101L);

        env.conversationService.deleteConversation("u2", "s:u1:u2");
        assertEquals(101L, env.syncPoints.getDeletedSeq("u2", "s:u1:u2"));
        assertEquals(0L, env.syncPoints.getMaxSeq("u2", "s:u1:u2"),
                "删除会话严禁借修改 max_seq 替代记录 deleted_seq");

        env.syncPoints.updateMaxSeqBatch(List.of(
                new UserConversationSyncPointRepository.MaxSeqUpdate("u2", "s:u1:u2", 101L)));
        env.syncPoints.updateReadSeqBatch(List.of(
                new UserConversationSyncPointRepository.ReadSeqUpdate("u2", "s:u1:u2", 95L)));
        assertEquals(101L, env.syncPoints.getDeletedSeq("u2", "s:u1:u2"));
        assertEquals(101L, env.syncPoints.getMaxSeq("u2", "s:u1:u2"));
        assertEquals(95L, env.syncPoints.getReadSeq("u2", "s:u1:u2"));
    }

    @Test
    void d2ClearDeleteRecreateDeleteAgainPreservesMonotonicBoundariesAndExclusiveMinSeq() {
        TestEnv env = new TestEnv();
        env.conversationService.ensureSingleChatConversations(List.of(singleReq("u1", "u2", "s:u1:u2", 50L)));
        env.syncPoints.updateMaxSeq("u2", "s:u1:u2", 50L);

        // 清空历史仅写入 min_seq=50（排除边界：seq <= 50 不可见，seq >= 51 可见），保留视图且不写 deleted_seq。
        env.syncPoints.updateMinSeq("u2", "s:u1:u2", 50L);
        assertNotNull(env.convRepo.findOne("u2", "s:u1:u2"));
        assertEquals(0L, env.syncPoints.getDeletedSeq("u2", "s:u1:u2"));

        // 视图意外缺失时，triggerSeq=50 受 min_seq 排除边界阻断，51 允许重建。
        env.convRepo.delete("u2", "s:u1:u2");
        assertFalse(env.conversationService.ensureSingleChatConversations(
                List.of(singleReq("u1", "u2", "s:u1:u2", 50L))).contains("s:u1:u2"));
        assertTrue(env.conversationService.ensureSingleChatConversations(
                List.of(singleReq("u1", "u2", "s:u1:u2", 51L))).contains("s:u1:u2"));

        // 第一次删除（用户进度 80）
        env.stateStore.setUserMaxSeq("u2", "s:u1:u2", 80L);
        env.conversationService.deleteConversation("u2", "s:u1:u2");
        assertEquals(80L, env.syncPoints.getDeletedSeq("u2", "s:u1:u2"));
        assertEquals(50L, env.syncPoints.getMinSeq("u2", "s:u1:u2"));
        assertFalse(env.conversationService.ensureSingleChatConversations(
                List.of(singleReq("u1", "u2", "s:u1:u2", 80L))).contains("s:u1:u2"));

        // 新消息 90 重建，再以 120 删除，最后低水位重试删除不得回退 deleted_seq。
        assertTrue(env.conversationService.ensureSingleChatConversations(
                List.of(singleReq("u1", "u2", "s:u1:u2", 90L))).contains("s:u1:u2"));
        env.stateStore.setUserMaxSeq("u2", "s:u1:u2", 120L);
        env.conversationService.deleteConversation("u2", "s:u1:u2");
        assertEquals(120L, env.syncPoints.getDeletedSeq("u2", "s:u1:u2"));

        env.stateStore.setUserMaxSeq("u2", "s:u1:u2", 60L);
        env.conversationService.deleteConversation("u2", "s:u1:u2");
        assertEquals(120L, env.syncPoints.getDeletedSeq("u2", "s:u1:u2"),
                "重复删除不得回退单调 deleted_seq");
    }

    @Test
    void d2ExtremeColdStateDeleteLeavesZeroBoundaryReproducibleExperiment() {
        TestEnv env = new TestEnv();
        // 极端冷态：Redis 热水位为空且 DB sync_point 全为 0，仅存在显式建出的视图。
        env.createNormalGroup("cold", "u1", List.of("u1", "u2"));
        assertNull(env.stateStore.getUserMaxSeq("u2", "g:cold"));
        assertEquals(0L, env.syncPoints.getMaxSeq("u2", "g:cold"));

        env.conversationService.deleteConversation("u2", "g:cold");
        assertNull(env.convRepo.findOne("u2", "g:cold"));
        assertEquals(0L, env.syncPoints.getDeletedSeq("u2", "g:cold"));
        assertEquals(1, env.versionLogs.count("u2", "g:cold", ConversationVersionOperation.DELETE));

        // 明确策略：无法证明用户见过任何消息时，不借全局 conv:maxSeq 臆断删除边界；后续到达的 seq=1 视作可见新消息。
        assertTrue(env.conversationService.ensureGroupChatConversations("cold", "g:cold", List.of("u1", "u2"), 1L));
        assertNotNull(env.convRepo.findOne("u2", "g:cold"));
    }

    @Test
    void d2ConcurrentCreateAndDeleteInterleavingBlocksCheckThenInsertResurrection() throws Exception {
        TestEnv env = new TestEnv();
        env.conversationService.ensureSingleChatConversations(List.of(singleReq("u1", "u2", "s:u1:u2", 10L)));
        env.syncPoints.updateMaxSeq("u2", "s:u1:u2", 101L);
        env.stateStore.setUserMaxSeq("u2", "s:u1:u2", 101L);
        // 仅删视图但 deleted_seq 尚未写入，迫使 ensure 通过乐观读并进入事务锁阶段。
        env.convRepo.delete("u2", "s:u1:u2");

        CountDownLatch ensurePassedOptimisticRead = new CountDownLatch(1);
        CountDownLatch deleteCommitted = new CountDownLatch(1);
        env.syncPoints.onBeforeLockByKeys = () -> {
            ensurePassedOptimisticRead.countDown();
            awaitLatch(deleteCommitted);
        };

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Set<String>> ensureFuture = pool.submit(() ->
                    env.conversationService.ensureSingleChatConversations(
                            List.of(singleReq("u1", "u2", "s:u1:u2", 101L))));
            assertTrue(ensurePassedOptimisticRead.await(5, TimeUnit.SECONDS));

            // 并发删除在 ensure 乐观读之后、事务加锁之前提交 deleted_seq=101。
            env.conversationService.deleteConversation("u2", "s:u1:u2");
            deleteCommitted.countDown();

            Set<String> confirmed = ensureFuture.get(5, TimeUnit.SECONDS);
            assertFalse(confirmed.contains("s:u1:u2"),
                    "事务内 lockByKeys 复核 deleted_seq=101 后必须阻断旧消息 101 复活");
            assertNull(env.convRepo.findOne("u2", "s:u1:u2"));
        } finally {
            pool.shutdownNow();
        }

        // 反向交错：ensure 先拿到 sync_point 行锁并提交插入，并发 delete 等待行锁释放后再物理删除该视图。
        TestEnv env2 = new TestEnv();
        env2.syncPoints.updateMaxSeq("u2", "s:u1:u2", 101L);
        env2.stateStore.setUserMaxSeq("u2", "s:u1:u2", 101L);
        CountDownLatch ensureHoldingLock = new CountDownLatch(1);
        CountDownLatch deleteWaitingOnLock = new CountDownLatch(1);
        env2.syncPoints.onAfterLockByKeysInsideTx = () -> {
            ensureHoldingLock.countDown();
            awaitLatch(deleteWaitingOnLock);
        };
        env2.syncPoints.onBeforeUpdateDeletedSeq = deleteWaitingOnLock::countDown;

        ExecutorService pool2 = Executors.newFixedThreadPool(2);
        try {
            Future<?> ensureFuture = pool2.submit(() ->
                    env2.conversationService.ensureSingleChatConversations(
                            List.of(singleReq("u1", "u2", "s:u1:u2", 101L))));
            assertTrue(ensureHoldingLock.await(5, TimeUnit.SECONDS));

            Future<?> deleteFuture = pool2.submit(() ->
                    env2.conversationService.deleteConversation("u2", "s:u1:u2"));
            ensureFuture.get(5, TimeUnit.SECONDS);
            deleteFuture.get(5, TimeUnit.SECONDS);

            assertNull(env2.convRepo.findOne("u2", "s:u1:u2"),
                    "先建后删并发串行后最终必须保持删除态");
            assertEquals(101L, env2.syncPoints.getDeletedSeq("u2", "s:u1:u2"));
            assertEquals(ConversationVersionOperation.DELETE,
                    env2.versionLogs.findLatest("u2").orElseThrow().getOperation());
        } finally {
            pool2.shutdownNow();
        }
    }

    // ======================== D1：群成员与会话视图事务收敛 ========================

    @Test
    void d1NormalGroupCreateAndAddMembersAtomicallyCreateViewsAndPreserveExistingSettings() {
        TestEnv env = new TestEnv();
        Group created = env.createNormalGroup("g1", "u1", List.of("u1", "u2"));
        assertEquals(1L, created.getMembershipVersion());
        assertNotNull(env.convRepo.findOne("u1", "g:g1"));
        assertNotNull(env.convRepo.findOne("u2", "g:g1"));
        assertEquals(1, env.versionLogs.count("u1", "g:g1", ConversationVersionOperation.INSERT));
        assertEquals(1, env.versionLogs.count("u2", "g:g1", ConversationVersionOperation.INSERT));

        // 已有成员配置草稿/置顶/免打扰，随后邀请新成员 u3 不得覆盖已有成员配置。
        SetConversationRequest pinAndMute = new SetConversationRequest();
        pinAndMute.setConversationId("g:g1");
        pinAndMute.setPinned(true);
        pinAndMute.setRecvMsgOpt(ReceiveOption.DO_NOT_DISTURB.getCode());
        pinAndMute.setAttachedInfo("{\"draft\":\"keep\"}");
        env.conversationService.setConversations(List.of("u1"), pinAndMute);

        GroupMembershipChangeResult added = env.groupCommandService.inviteMembers(
                "g1", "u1", List.of(member("g1", "u3", GroupMemberRoleEnum.MEMBER)));
        assertEquals(2L, added.getMembershipVersion());
        assertEquals(List.of("u3"), added.getChangedUserIds());
        assertNotNull(env.convRepo.findOne("u3", "g:g1"));
        assertEquals(1, env.versionLogs.count("u3", "g:g1", ConversationVersionOperation.INSERT));
        assertEquals(1, env.versionLogs.count("u1", "g:g1", ConversationVersionOperation.INSERT),
                "已有成员不得重复追加 INSERT 日志");

        UserConversation u1View = env.convRepo.findOne("u1", "g:g1");
        assertTrue(u1View.isPinned());
        assertEquals(ReceiveOption.DO_NOT_DISTURB.getCode(), u1View.getReceiveOpt());
        assertEquals("{\"draft\":\"keep\"}", u1View.getAttachedInfo());
    }

    @Test
    void d1NormalGroupViewCreationFailureRollsBackGroupAndMembershipAtomically() {
        TestEnv env = new TestEnv();
        env.versionLogs.failNextAppendBatch.set(true);

        assertThrows(IllegalStateException.class, () -> env.createNormalGroup("g_fail", "u1", List.of("u1", "u2")));
        assertFalse(env.groupRepo.exists("g_fail"), "建群内会话日志失败必须回滚群主记录");
        assertTrue(env.groupMemberRepo.findMemberUserIds("g_fail").isEmpty(), "建群失败不得残留孤立成员");
        assertNull(env.convRepo.findOne("u1", "g:g_fail"));

        // 正常建群后，新增成员时视图/日志写入失败必须整体回滚成员、epoch 与 membershipVersion。
        env.createNormalGroup("g_ok", "u1", List.of("u1", "u2"));
        env.versionLogs.failNextAppendBatch.set(true);

        assertThrows(IllegalStateException.class, () -> env.groupCommandService.addMembers(
                "g_ok", List.of(member("g_ok", "u3", GroupMemberRoleEnum.MEMBER))));
        assertEquals(1L, env.groupRepo.findById("g_ok").orElseThrow().getMembershipVersion(),
                "新增成员失败必须回滚 membershipVersion");
        assertFalse(env.groupMemberRepo.existsByGroupAndUser("g_ok", "u3"),
                "新增成员失败不得留下已入群但无会话视图的状态");
        assertNull(env.convRepo.findOne("u3", "g:g_ok"));
    }

    @Test
    void d1SuperGroupAndAutoUpgradedGroupCreateZeroViews() {
        TestEnv env = new TestEnv();
        Group superGroup = new Group();
        superGroup.setGroupId("sg1");
        superGroup.setGroupName("超级群");
        superGroup.setGroupType(GroupTypeEnum.SUPER_GROUP);
        env.groupCommandService.createGroup(superGroup, List.of(
                member("sg1", "u1", GroupMemberRoleEnum.OWNER),
                member("sg1", "u2", GroupMemberRoleEnum.MEMBER)));
        env.groupCommandService.addMembers("sg1", List.of(member("sg1", "u3", GroupMemberRoleEnum.MEMBER)));

        assertNull(env.convRepo.findOne("u1", "g:sg1"));
        assertNull(env.convRepo.findOne("u2", "g:sg1"));
        assertNull(env.convRepo.findOne("u3", "g:sg1"));
        assertEquals(0, env.versionLogs.count("u1", "g:sg1", ConversationVersionOperation.INSERT));

        // 初始成员数超过普通群阈值（测试阈值 10）自动升格为 SUPER_GROUP，禁止写扩散视图。
        List<GroupMember> elevenMembers = new ArrayList<>();
        for (int i = 1; i <= 11; i++) {
            elevenMembers.add(member("g_auto", "m" + i, i == 1 ? GroupMemberRoleEnum.OWNER : GroupMemberRoleEnum.MEMBER));
        }
        Group autoGroup = new Group();
        autoGroup.setGroupId("g_auto");
        autoGroup.setGroupName("超阈自动升格群");
        autoGroup.setGroupType(GroupTypeEnum.NORMAL_GROUP);
        Group savedAuto = env.groupCommandService.createGroup(autoGroup, elevenMembers);
        assertEquals(GroupTypeEnum.SUPER_GROUP, savedAuto.getGroupType());
        assertNull(env.convRepo.findOne("m1", "g:g_auto"));
    }

    @Test
    void d1LeaveRejoinAndDeleteRejoinUseExplicitDomainCreationWithoutTriggerSeqZero() {
        TestEnv env = new TestEnv();
        env.createNormalGroup("g_rejoin", "u1", List.of("u1", "u2"));
        env.stateStore.setUserMaxSeq("u2", "g:g_rejoin", 50L);
        env.syncPoints.updateMaxSeq("u2", "g:g_rejoin", 50L);

        // u2 主动删除群会话后退群，再重新加入：显式入群在同一事务重建视图，不依赖 triggerSeq=0，且保留历史删除边界。
        env.conversationService.deleteConversation("u2", "g:g_rejoin");
        assertNull(env.convRepo.findOne("u2", "g:g_rejoin"));
        assertEquals(50L, env.syncPoints.getDeletedSeq("u2", "g:g_rejoin"));

        env.groupCommandService.leaveGroup("g_rejoin", "u2");
        assertFalse(env.groupMemberRepo.existsByGroupAndUser("g_rejoin", "u2"));

        GroupMembershipChangeResult rejoin = env.groupCommandService.addMembers(
                "g_rejoin", List.of(member("g_rejoin", "u2", GroupMemberRoleEnum.MEMBER)));
        assertEquals(3L, rejoin.getMembershipVersion());
        assertNotNull(env.convRepo.findOne("u2", "g:g_rejoin"), "重新入群必须显式恢复群会话视图");
        assertEquals(2, env.versionLogs.count("u2", "g:g_rejoin", ConversationVersionOperation.INSERT));
        assertEquals(50L, env.syncPoints.getDeletedSeq("u2", "g:g_rejoin"),
                "显式重入不得篡改或回退既有 deleted_seq");
        assertEquals(2, env.groupEpochRepo.epochsOf("g_rejoin", "u2").size(),
                "退群重入必须开启新的 GroupMemberEpoch 隔离离群期间可见范围");
    }

    // ======================== D3：Redis 就绪标记故障探针 R01–R10 ========================

    @Test
    void d3ProbeR01DeleteCommitSucceedsFirstInvalidateFailsThenBoundedRetryConverges() {
        TestEnv env = new TestEnv();
        env.conversationService.ensureSingleChatConversations(List.of(singleReq("u1", "u2", "s:u1:u2", 5L)));
        env.stateStore.forceReadyToken("s:u1:u2", ConversationStateStore.VIEW_READY_VALUE);
        env.stateStore.failNextInvalidateCount.set(1);

        env.conversationService.deleteConversation("u2", "s:u1:u2");
        assertNull(env.convRepo.findOne("u2", "s:u1:u2"));
        // 即使首次提交后失效失败，删除前预写的 DEL:* 已阻断陈旧 R。
        assertTrue(env.stateStore.getConversationViewReadyToken("s:u1:u2")
                .startsWith(ConversationStateStore.VIEW_DELETE_PENDING_PREFIX));

        env.clock.addAndGet(500L);
        env.invalidator.drainAllNow();
        assertTrue(env.stateStore.getConversationViewReadyToken("s:u1:u2")
                .startsWith(ConversationStateStore.VIEW_DELETED_PREFIX));
    }

    @Test
    void d3ProbeR02RedisInvalidateExhaustsRetriesDeleteStaysAvailableAndSyncSelfHeals() {
        TestEnv env = new TestEnv();
        env.conversationService.ensureSingleChatConversations(List.of(singleReq("u1", "u2", "s:u1:u2", 10L)));
        env.syncPoints.updateMaxSeq("u2", "s:u1:u2", 10L);
        env.stateStore.forceReadyToken("s:u1:u2", ConversationStateStore.VIEW_READY_VALUE);
        env.stateStore.failAllRedisWrites.set(true);

        // Redis 完全故障期间，删除事务仍可正常提交（fail-open 不阻塞删除可用性）。
        env.conversationService.deleteConversation("u2", "s:u1:u2");
        assertNull(env.convRepo.findOne("u2", "s:u1:u2"));
        assertEquals(10L, env.syncPoints.getDeletedSeq("u2", "s:u1:u2"));

        // 耗尽全部重试后 Redis 仍残留陈旧 R。
        for (int i = 0; i < 6; i++) {
            env.clock.addAndGet(5_000L);
            env.invalidator.drainAllNow();
        }
        assertEquals(ConversationStateStore.VIEW_READY_VALUE, env.stateStore.getConversationViewReadyToken("s:u1:u2"));

        // 新消息 11 在陈旧 R 期间跳过建会话但已落盘同步点 max_seq=11；u2 重连同步仍可自愈视图。
        env.syncPoints.updateMaxSeq("u2", "s:u1:u2", 11L);
        ConversationIncrementalSyncResult sync = env.conversationService.syncConversations("u2", "", 0L, 0L);
        assertNotNull(env.convRepo.findOne("u2", "s:u1:u2"));
        assertTrue(sync.getInsert().stream().anyMatch(c -> "s:u1:u2".equals(c.getConversationId())));
    }

    @Test
    void d3ProbeR03ProcessCrashAfterCommitBeforePostCommitCallbackLeavesDelBlockingCas() {
        TestEnv env = new TestEnv();
        env.conversationService.ensureSingleChatConversations(List.of(singleReq("u1", "u2", "s:u1:u2", 10L)));
        env.stateStore.forceReadyToken("s:u1:u2", ConversationStateStore.VIEW_READY_VALUE);
        // 模拟提交后进程崩溃：拦截提交后回调前的失效执行（通过自定义抛 Error 或直接禁用 postCommit 执行）。
        env.stateStore.simulatePostCommitCrashSkipInvalidate.set(true);

        env.conversationService.deleteConversation("u2", "s:u1:u2");
        assertNull(env.convRepo.findOne("u2", "s:u1:u2"));
        String tokenAfterCrash = env.stateStore.getConversationViewReadyToken("s:u1:u2");
        assertNotNull(tokenAfterCrash);
        assertTrue(tokenAfterCrash.startsWith(ConversationStateStore.VIEW_DELETE_PENDING_PREFIX),
                "提交前预写的 DEL:* 必须在进程提交后崩溃时防止 Redis 残留 R");
        assertFalse(env.stateStore.markConversationViewReadyIfUnchanged(
                "s:u1:u2", tokenAfterCrash, ConversationStateStore.VIEW_READY_VALUE),
                "DEL:* 状态下任何 CAS 写入 R 均必须被拒绝");
    }

    @Test
    void d3ProbeR04PreDeleteSucceedsDbRollsBackThenDelClearedAndEnsureCanRecover() {
        TestEnv env = new TestEnv();
        env.conversationService.ensureSingleChatConversations(List.of(singleReq("u1", "u2", "s:u1:u2", 10L)));
        env.stateStore.forceReadyToken("s:u1:u2", ConversationStateStore.VIEW_READY_VALUE);
        env.versionLogs.failNextAppend.set(true);

        assertThrows(IllegalStateException.class, () -> env.conversationService.deleteConversation("u2", "s:u1:u2"));
        assertNotNull(env.convRepo.findOne("u2", "s:u1:u2"), "DB 回滚后视图应保持存在");
        assertEquals(0L, env.syncPoints.getDeletedSeq("u2", "s:u1:u2"), "DB 回滚后 deleted_seq 不应写入");
        String tokenAfterRollback = env.stateStore.getConversationViewReadyToken("s:u1:u2");
        assertTrue(tokenAfterRollback.startsWith(ConversationStateStore.VIEW_DELETED_PREFIX),
                "回滚后 finally 应将 DEL:* 转为 D:* 解除写阻塞");
        assertTrue(env.stateStore.markConversationViewReadyIfUnchanged(
                "s:u1:u2", tokenAfterRollback, ConversationStateStore.VIEW_READY_VALUE),
                "回滚后的下一次 ensure 应可正常将 D:* CAS 回 R");
    }

    @Test
    void d3ProbeR05ConcurrentEnsureAndCasDuringDeleteBlockedByDel() throws Exception {
        TestEnv env = new TestEnv();
        env.conversationService.ensureSingleChatConversations(List.of(singleReq("u1", "u2", "s:u1:u2", 10L)));
        env.stateStore.forceReadyToken("s:u1:u2", ConversationStateStore.VIEW_READY_VALUE);

        // 先模拟冷未命中探针 P:1 已在删除之前被另一线程读取。
        env.stateStore.forceReadyToken("s:u1:u2", null);
        String probeBeforeDelete = env.stateStore.claimConversationViewProbeTokenIfAbsent("s:u1:u2");
        assertTrue(probeBeforeDelete.startsWith(ConversationStateStore.VIEW_PENDING_PROBE_PREFIX));

        CountDownLatch insideDeleteTx = new CountDownLatch(1);
        CountDownLatch concurrentCasAttempted = new CountDownLatch(1);
        env.syncPoints.onBeforeUpdateDeletedSeq = () -> {
            insideDeleteTx.countDown();
            awaitLatch(concurrentCasAttempted);
        };

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> deleteFuture = pool.submit(() -> env.conversationService.deleteConversation("u2", "s:u1:u2"));
            assertTrue(insideDeleteTx.await(5, TimeUnit.SECONDS));

            // 删除事务持有期间，另一线程以旧 probe 令牌尝试 CAS 写 R 必须失败。
            boolean casWithOldProbe = env.stateStore.markConversationViewReadyIfUnchanged(
                    "s:u1:u2", probeBeforeDelete, ConversationStateStore.VIEW_READY_VALUE);
            boolean casWithNull = env.stateStore.markConversationViewReadyIfUnchanged(
                    "s:u1:u2", null, ConversationStateStore.VIEW_READY_VALUE);
            assertFalse(casWithOldProbe);
            assertFalse(casWithNull);
            concurrentCasAttempted.countDown();
            deleteFuture.get(5, TimeUnit.SECONDS);

            assertTrue(env.stateStore.getConversationViewReadyToken("s:u1:u2")
                    .startsWith(ConversationStateStore.VIEW_DELETED_PREFIX));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void d3ProbeR06EvictedDeleteTokenDelayedCasCannotCauseAbaWithProbeToken() {
        TestEnv env = new TestEnv();
        // T1 冷未命中先占位 P:<uuid>，避免以 expected=null 执行 CAS。
        String probeToken = env.stateStore.claimConversationViewProbeTokenIfAbsent("s:u1:u2");
        assertTrue(probeToken.startsWith(ConversationStateStore.VIEW_PENDING_PROBE_PREFIX));

        // T2 删除并写入 D:<uuid>，随后 D:<uuid> 被 Redis 淘汰变回 null。
        env.stateStore.invalidateConversationViewReady("s:u1:u2");
        env.stateStore.evictViewReadyKey("s:u1:u2");
        assertNull(env.stateStore.getConversationViewReadyToken("s:u1:u2"));

        // T1 延迟执行 CAS(expected=probeToken -> R)，因当前为 null != probeToken 必须失败，彻底消除 ABA。
        assertFalse(env.stateStore.markConversationViewReadyIfUnchanged(
                "s:u1:u2", probeToken, ConversationStateStore.VIEW_READY_VALUE));
        assertNull(env.stateStore.getConversationViewReadyToken("s:u1:u2"));
    }

    @Test
    void d3ProbeR07RedisFailoverRestoresStaleRAfterDeleteAndSyncSelfHeals() {
        TestEnv env = new TestEnv();
        env.conversationService.ensureSingleChatConversations(List.of(singleReq("u1", "u2", "s:u1:u2", 20L)));
        env.syncPoints.updateMaxSeq("u2", "s:u1:u2", 20L);
        env.conversationService.deleteConversation("u2", "s:u1:u2");
        assertTrue(env.stateStore.getConversationViewReadyToken("s:u1:u2")
                .startsWith(ConversationStateStore.VIEW_DELETED_PREFIX));

        // Redis 主从异步切换回滚出旧的 "R"；期间消息 21 跳过 ensure 但写入了 max_seq=21。
        env.stateStore.forceReadyToken("s:u1:u2", ConversationStateStore.VIEW_READY_VALUE);
        env.syncPoints.updateMaxSeq("u2", "s:u1:u2", 21L);
        assertNull(env.convRepo.findOne("u2", "s:u1:u2"));

        ConversationIncrementalSyncResult sync = env.conversationService.syncConversations("u2", "", 0L, 0L);
        assertNotNull(env.convRepo.findOne("u2", "s:u1:u2"));
        assertTrue(sync.getInsert().stream().anyMatch(c -> "s:u1:u2".equals(c.getConversationId())));
    }

    @Test
    void d3ProbeR08StaleRSingleChatMessageDeliveredThenZeroNextMessagesSyncSelfHeals() {
        // 路径 A：持久同步点 max_seq=102 > deleted_seq=101，此后永久无下一条消息。
        TestEnv envDb = new TestEnv();
        envDb.conversationService.ensureSingleChatConversations(List.of(singleReq("u1", "u2", "s:u1:u2", 101L)));
        envDb.syncPoints.updateMaxSeq("u2", "s:u1:u2", 101L);
        envDb.conversationService.deleteConversation("u2", "s:u1:u2");
        ConversationIncrementalSyncResult afterDelete =
                envDb.conversationService.syncConversations("u2", "", 0L, 0L);
        assertTrue(afterDelete.getInsert().isEmpty());

        // 错误 R 存在期间消息 102 成功受理、写历史、推进 sync_point.max_seq=102，此后永久无消息 103。
        envDb.stateStore.forceReadyToken("s:u1:u2", ConversationStateStore.VIEW_READY_VALUE);
        envDb.syncPoints.updateMaxSeq("u2", "s:u1:u2", 102L);
        assertNull(envDb.convRepo.findOne("u2", "s:u1:u2"));

        ConversationIncrementalSyncResult incremental = envDb.conversationService.syncConversations(
                "u2", afterDelete.getVersionId(), afterDelete.getVersion(), afterDelete.getIdHash());
        assertNotNull(envDb.convRepo.findOne("u2", "s:u1:u2"), "无后续消息时增量同步必须自愈补建缺失单聊视图");
        assertTrue(incremental.getInsert().stream().anyMatch(c -> "s:u1:u2".equals(c.getConversationId())));

        // 路径 B：异步刷库尚未完成（DB 仍 max_seq=101），但热 uc:max=102 已推进，重连同步立刻可自愈。
        TestEnv envHot = new TestEnv();
        envHot.conversationService.ensureSingleChatConversations(List.of(singleReq("u1", "u2", "s:u1:u2", 101L)));
        envHot.syncPoints.updateMaxSeq("u2", "s:u1:u2", 101L);
        envHot.conversationService.deleteConversation("u2", "s:u1:u2");
        envHot.stateStore.setUserMaxSeq("u2", "s:u1:u2", 102L);

        ConversationIncrementalSyncResult hotSync = envHot.conversationService.syncConversations("u2", "", 0L, 0L);
        assertNotNull(envHot.convRepo.findOne("u2", "s:u1:u2"));
        assertTrue(hotSync.getInsert().stream().anyMatch(c -> "s:u1:u2".equals(c.getConversationId())));
    }

    @Test
    void d3ProbeR09SingleChatOneSideMissingOtherExistsInaccurateReadyRepairedOnlyForMissingSide() {
        TestEnv env = new TestEnv();
        env.conversationService.ensureSingleChatConversations(List.of(singleReq("u1", "u2", "s:u1:u2", 5L)));
        env.convRepo.delete("u2", "s:u1:u2");
        env.syncPoints.updateMaxSeq("u2", "s:u1:u2", 5L);
        env.stateStore.forceReadyToken("s:u1:u2", ConversationStateStore.VIEW_READY_VALUE);

        int u1LogsBefore = env.versionLogs.count("u1", "s:u1:u2", ConversationVersionOperation.INSERT);
        env.conversationService.syncConversations("u2", "", 0L, 0L);

        assertNotNull(env.convRepo.findOne("u2", "s:u1:u2"));
        assertEquals(u1LogsBefore, env.versionLogs.count("u1", "s:u1:u2", ConversationVersionOperation.INSERT),
                "修复 u2 单侧缺失视图不得干扰已存在的 u1");
    }

    @Test
    void d3ProbeR10NormalGroupSingleMemberDeletedStaleRGroupPermanentlySilentSyncSelfHeals() {
        TestEnv env = new TestEnv();
        env.createNormalGroup("crew", "u1", List.of("u1", "u2", "u3"));
        // 同时建立一个超级群，确保同步自愈不会为 SUPER_GROUP 建视图。
        Group superGroup = new Group();
        superGroup.setGroupId("sg_big");
        superGroup.setGroupName("大型超级群");
        superGroup.setGroupType(GroupTypeEnum.SUPER_GROUP);
        env.groupCommandService.createGroup(superGroup, List.of(
                member("sg_big", "u1", GroupMemberRoleEnum.OWNER),
                member("sg_big", "u2", GroupMemberRoleEnum.MEMBER)));

        env.syncPoints.updateMaxSeq("u2", "g:crew", 101L);
        env.conversationService.deleteConversation("u2", "g:crew");
        env.groupCommandService.leaveGroup("crew", "u3");
        env.convRepo.delete("u3", "g:crew");

        // 陈旧 R:1 导致消息 102 跳过群视图保障，此后群组永久静默；同时给超级群写入同步点作为对照。
        env.stateStore.forceReadyToken("g:crew", ConversationStateStore.groupViewReadyValue(1L));
        env.syncPoints.updateMaxSeq("u2", "g:crew", 102L);
        env.syncPoints.updateMaxSeq("u3", "g:crew", 102L);
        env.syncPoints.updateMaxSeq("u2", "g:sg_big", 50L);

        ConversationIncrementalSyncResult u2Sync = env.conversationService.syncConversations("u2", "", 0L, 0L);
        ConversationIncrementalSyncResult u3Sync = env.conversationService.syncConversations("u3", "", 0L, 0L);

        assertNotNull(env.convRepo.findOne("u2", "g:crew"),
                "在群普通群成员删后遇到陈旧 R 且群长期静默，同步时必须依据持久同步点自愈群视图");
        assertTrue(u2Sync.getInsert().stream().anyMatch(c -> "g:crew".equals(c.getConversationId())));
        assertNull(env.convRepo.findOne("u2", "g:sg_big"),
                "同步自愈严禁为 SUPER_GROUP 创建全员视图");
        assertNull(env.convRepo.findOne("u3", "g:crew"),
                "已退群成员不得被同步自愈恢复群会话视图");
        assertTrue(u3Sync.getInsert().isEmpty());
    }

    // ======================== D6：首次上线接口收敛 ========================

    @Test
    void d6ConvergedContractsRemoveLegacyMethodsDefaultsAndRejectNonPositiveTriggerSeq() throws Exception {
        assertThrows(NoSuchMethodException.class, () -> ConversationService.class.getMethod(
                "createSingleChatConversation", String.class, String.class, String.class, int.class));
        assertThrows(NoSuchMethodException.class, () -> ConversationService.class.getMethod(
                "createGroupChatConversations", String.class, String.class, List.class));

        Method ensureSingle = ConversationService.class.getMethod("ensureSingleChatConversations", List.class);
        Method ensureGroup = ConversationService.class.getMethod(
                "ensureGroupChatConversations", String.class, String.class, List.class, long.class);
        assertFalse(ensureSingle.isDefault(), "ensureSingleChatConversations 不得保留 default 降级体");
        assertFalse(ensureGroup.isDefault(), "ensureGroupChatConversations 不得保留 default 降级体");

        assertThrows(NoSuchMethodException.class, () -> UserConversationRepository.class.getMethod(
                "insertIfAbsent", UserConversation.class));
        assertThrows(NoSuchMethodException.class, () -> UserConversationRepository.class.getMethod(
                "insertIfAbsentBatch", List.class));
        assertTrue(Modifier.isAbstract(UserConversationRepository.class
                .getMethod("createIfAbsent", UserConversation.class).getModifiers()));
        assertTrue(Modifier.isAbstract(UserConversationRepository.class
                .getMethod("createIfAbsentBatch", List.class).getModifiers()));
        assertTrue(Modifier.isAbstract(UserConversationRepository.class
                .getMethod("findExistingKeys", Collection.class).getModifiers()));

        assertThrows(NoSuchMethodException.class, () -> ConversationVersionLogRepository.class.getMethod(
                "appendBatchEntries", List.class));
        assertTrue(Modifier.isAbstract(ConversationVersionLogRepository.class
                .getMethod("appendBatch", List.class).getModifiers()));

        // triggerSeq <= 0 即使在视图已存在时也必须第一时间拒绝。
        TestEnv env = new TestEnv();
        env.conversationService.ensureSingleChatConversations(List.of(singleReq("u1", "u2", "s:u1:u2", 1L)));
        assertThrows(IllegalArgumentException.class, () -> env.conversationService.ensureSingleChatConversations(
                List.of(singleReq("u1", "u2", "s:u1:u2", 0L))));
        assertThrows(IllegalArgumentException.class, () -> env.conversationService.ensureSingleChatConversations(
                List.of(singleReq("u1", "u2", "s:u1:u2", -3L))));
        assertThrows(IllegalArgumentException.class, () -> env.conversationService.ensureGroupChatConversations(
                "crew", "g:crew", List.of("u1", "u2"), 0L));
        assertThrows(IllegalArgumentException.class, () -> env.conversationService.ensureGroupChatConversations(
                "crew", "g:crew", List.of("u1", "u2"), -1L));
    }

    // ======================== 测试夹具 ========================

    private static EnsureSingleConversationRequest singleReq(
            String sender,
            String receiver,
            String convId,
            long triggerSeq) {
        EnsureSingleConversationRequest req = new EnsureSingleConversationRequest();
        req.setSenderId(sender);
        req.setReceiverId(receiver);
        req.setConversationId(convId);
        req.setConversationType(ChatType.PRIVATE.getCode());
        req.setTriggerSeq(triggerSeq);
        return req;
    }

    private static GroupMember member(String groupId, String userId, GroupMemberRoleEnum role) {
        GroupMember m = new GroupMember();
        m.setGroupId(groupId);
        m.setUserId(userId);
        m.setRoleLevel(role);
        m.setJoinTime(System.currentTimeMillis());
        return m;
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }

    private static final class TestEnv {
        final AtomicLong clock = new AtomicLong(1_000L);
        final PostCommitCacheInvalidator invalidator = new PostCommitCacheInvalidator(
                100, 3, 100L, 1_000L, clock::get, false);
        final TransactionalConvRepo convRepo = new TransactionalConvRepo();
        final TransactionalVersionLogRepo versionLogs = new TransactionalVersionLogRepo();
        final TransactionalSyncPointRepo syncPoints = new TransactionalSyncPointRepo(convRepo);
        final TransactionalGroupRepo groupRepo = new TransactionalGroupRepo();
        final TransactionalGroupMemberRepo groupMemberRepo = new TransactionalGroupMemberRepo();
        final TransactionalGroupEpochRepo groupEpochRepo = new TransactionalGroupEpochRepo();
        final InMemoryStateStore stateStore = new InMemoryStateStore();
        final ConversationPermissionServiceImpl permissionService =
                ConversationPermissionServiceTestFactory.create(groupMemberRepo);
        final ConversationDeliveryPreferenceRepository deliveryPrefRepo =
                mock(ConversationDeliveryPreferenceRepository.class);
        final GroupPermissionMetadataCache permissionMetadataCache = mock(GroupPermissionMetadataCache.class);
        final GroupRealtimeNotifier groupRealtimeNotifier = mock(GroupRealtimeNotifier.class);
        final PersistenceTransactionExecutor txExecutor;
        final ConversationViewCache viewCache;
        final ConversationSettingsMutationService mutationService;
        final ConversationServiceImpl conversationService;
        final GroupMembershipCommandServiceImpl groupCommandService;

        @SuppressWarnings({"rawtypes", "unchecked"})
        TestEnv() {
            CacheStore cacheStore = mock(CacheStore.class);
            CacheRegion<UserConversation> detailCache = mock(CacheRegion.class);
            CacheRegion<List<String>> listCache = mock(CacheRegion.class);
            when(cacheStore.region(anyString(), any(Class.class), any())).thenReturn(detailCache);
            when(cacheStore.listRegion(anyString(), any(Class.class), any())).thenReturn(listCache);
            when(detailCache.getOrLoad(anyString(), any())).thenAnswer(inv -> {
                java.util.function.Supplier<UserConversation> loader = inv.getArgument(1);
                return loader.get();
            });
            when(listCache.getOrLoad(anyString(), any())).thenAnswer(inv -> {
                java.util.function.Supplier<List<String>> loader = inv.getArgument(1);
                return loader.get();
            });
            this.txExecutor = runnable -> {
                Snapshot snap = takeSnapshot();
                try {
                    runnable.run();
                } catch (RuntimeException ex) {
                    restoreSnapshot(snap);
                    throw ex;
                } finally {
                    syncPoints.releaseCurrentThreadLocks();
                }
            };
            this.viewCache = new ConversationViewCache(
                    convRepo, deliveryPrefRepo, cacheStore, permissionService, invalidator);
            this.mutationService = new ConversationSettingsMutationService(
                    convRepo,
                    versionLogs,
                    deliveryPrefRepo,
                    syncPoints,
                    groupRepo,
                    stateStore,
                    permissionService,
                    txExecutor,
                    viewCache);
            this.conversationService = new ConversationServiceImpl(
                    viewCache, mutationService, convRepo, versionLogs, permissionService);
            this.groupCommandService = new GroupMembershipCommandServiceImpl(
                    groupRepo,
                    groupMemberRepo,
                    groupEpochRepo,
                    new GroupMembershipSnapshotInitializer(groupRepo, groupMemberRepo, groupEpochRepo),
                    txExecutor,
                    permissionMetadataCache,
                    mutationService,
                    viewCache,
                    groupRealtimeNotifier,
                    10);
        }

        Group createNormalGroup(String groupId, String ownerId, List<String> userIds) {
            Group group = new Group();
            group.setGroupId(groupId);
            group.setGroupName("Group-" + groupId);
            group.setGroupType(GroupTypeEnum.NORMAL_GROUP);
            List<GroupMember> members = new ArrayList<>();
            for (String uid : userIds) {
                members.add(member(groupId, uid, uid.equals(ownerId)
                        ? GroupMemberRoleEnum.OWNER
                        : GroupMemberRoleEnum.MEMBER));
            }
            return groupCommandService.createGroup(group, members);
        }

        private Snapshot takeSnapshot() {
            return new Snapshot(
                    convRepo.snapshot(),
                    versionLogs.snapshot(),
                    syncPoints.snapshot(),
                    groupRepo.snapshot(),
                    groupMemberRepo.snapshot(),
                    groupEpochRepo.snapshot());
        }

        private void restoreSnapshot(Snapshot snap) {
            convRepo.restore(snap.convs);
            versionLogs.restore(snap.logs);
            syncPoints.restore(snap.syncs);
            groupRepo.restore(snap.groups);
            groupMemberRepo.restore(snap.members);
            groupEpochRepo.restore(snap.epochs);
        }

        private record Snapshot(
                Map<ConversationKey, UserConversation> convs,
                TransactionalVersionLogRepo.LogSnapshot logs,
                Map<ConversationKey, UserConversationSyncPoint> syncs,
                Map<String, Group> groups,
                Map<String, Map<String, GroupMember>> members,
                List<GroupMemberEpoch> epochs) {
        }
    }

    private static final class TransactionalConvRepo implements UserConversationRepository {
        final Map<ConversationKey, UserConversation> store = new ConcurrentHashMap<>();

        Map<ConversationKey, UserConversation> snapshot() {
            Map<ConversationKey, UserConversation> copy = new HashMap<>();
            store.forEach((k, v) -> copy.put(k, copyConv(v)));
            return copy;
        }

        void restore(Map<ConversationKey, UserConversation> snap) {
            store.clear();
            store.putAll(snap);
        }

        @Override
        public UserConversation findOne(String ownerUserId, String conversationId) {
            UserConversation found = store.get(new ConversationKey(ownerUserId, conversationId));
            return found == null ? null : copyConv(found);
        }

        @Override
        public List<UserConversation> findByIds(String ownerUserId, List<String> conversationIds) {
            List<UserConversation> out = new ArrayList<>();
            for (String id : conversationIds) {
                UserConversation found = findOne(ownerUserId, id);
                if (found != null) {
                    out.add(found);
                }
            }
            return out;
        }

        @Override
        public List<UserConversation> findAll(String ownerUserId) {
            return store.values().stream()
                    .filter(v -> ownerUserId.equals(v.getOwnerUserId()))
                    .map(TransactionalConvRepo::copyConv)
                    .toList();
        }

        @Override
        public List<String> findConversationIds(String ownerUserId) {
            return findAll(ownerUserId).stream().map(UserConversation::getConversationId).sorted().toList();
        }

        @Override
        public List<String> findNotNotifyConversationIds(String ownerUserId) {
            return findAll(ownerUserId).stream()
                    .filter(c -> c.getReceiveOpt() != ReceiveOption.RECEIVE.getCode())
                    .map(UserConversation::getConversationId)
                    .toList();
        }

        @Override
        public List<String> findPinnedConversationIds(String ownerUserId) {
            return findAll(ownerUserId).stream()
                    .filter(UserConversation::isPinned)
                    .map(UserConversation::getConversationId)
                    .toList();
        }

        @Override
        public List<String> findExistingOwnerUserIds(List<String> ownerUserIds, String conversationId) {
            List<String> out = new ArrayList<>();
            for (String uid : ownerUserIds) {
                if (store.containsKey(new ConversationKey(uid, conversationId))) {
                    out.add(uid);
                }
            }
            return out;
        }

        @Override
        public Set<ConversationKey> findExistingKeys(Collection<ConversationKey> keys) {
            Set<ConversationKey> out = new HashSet<>();
            for (ConversationKey k : keys) {
                if (store.containsKey(k)) {
                    out.add(k);
                }
            }
            return out;
        }

        @Override
        public boolean createIfAbsent(UserConversation conversation) {
            ConversationKey key = new ConversationKey(conversation.getOwnerUserId(), conversation.getConversationId());
            return store.putIfAbsent(key, copyConv(conversation)) == null;
        }

        @Override
        public List<ConversationKey> createIfAbsentBatch(List<UserConversation> conversations) {
            List<ConversationKey> inserted = new ArrayList<>();
            for (UserConversation c : conversations) {
                if (createIfAbsent(c)) {
                    inserted.add(new ConversationKey(c.getOwnerUserId(), c.getConversationId()));
                }
            }
            return inserted;
        }

        @Override
        public void saveAll(List<UserConversation> conversations) {
            for (UserConversation c : conversations) {
                store.put(new ConversationKey(c.getOwnerUserId(), c.getConversationId()), copyConv(c));
            }
        }

        @Override
        public void updateFields(String ownerUserId, String conversationId, Map<String, Object> fields) {
            store.computeIfPresent(new ConversationKey(ownerUserId, conversationId), (k, existing) -> {
                if (fields.containsKey("pinned")) {
                    existing.setPinned((Boolean) fields.get("pinned"));
                }
                if (fields.containsKey("receiveOpt")) {
                    existing.setReceiveOpt((Integer) fields.get("receiveOpt"));
                }
                if (fields.containsKey("attachedInfo")) {
                    existing.setAttachedInfo((String) fields.get("attachedInfo"));
                }
                return existing;
            });
        }

        @Override
        public void updateBatchFields(List<String> ownerUserIds, String conversationId, Map<String, Object> fields) {
            for (String uid : ownerUserIds) {
                updateFields(uid, conversationId, fields);
            }
        }

        @Override
        public void delete(String ownerUserId, String conversationId) {
            store.remove(new ConversationKey(ownerUserId, conversationId));
        }

        private static UserConversation copyConv(UserConversation s) {
            UserConversation c = new UserConversation();
            c.setOwnerUserId(s.getOwnerUserId());
            c.setConversationId(s.getConversationId());
            c.setChatType(s.getChatType());
            c.setTargetId(s.getTargetId());
            c.setReceiveOpt(s.getReceiveOpt());
            c.setPinned(s.isPinned());
            c.setAttachedInfo(s.getAttachedInfo());
            return c;
        }
    }

    private static final class TransactionalSyncPointRepo implements UserConversationSyncPointRepository {
        private final TransactionalConvRepo convRepo;
        private final Map<ConversationKey, UserConversationSyncPoint> store = new ConcurrentHashMap<>();
        private final Map<ConversationKey, ReentrantLock> locks = new ConcurrentHashMap<>();
        private final ThreadLocal<List<ReentrantLock>> heldLocks = ThreadLocal.withInitial(ArrayList::new);
        volatile Runnable onBeforeLockByKeys;
        volatile Runnable onAfterLockByKeysInsideTx;
        volatile Runnable onBeforeUpdateDeletedSeq;

        TransactionalSyncPointRepo(TransactionalConvRepo convRepo) {
            this.convRepo = convRepo;
        }

        Map<ConversationKey, UserConversationSyncPoint> snapshot() {
            Map<ConversationKey, UserConversationSyncPoint> copy = new HashMap<>();
            store.forEach((k, v) -> copy.put(k, copySp(v)));
            return copy;
        }

        void restore(Map<ConversationKey, UserConversationSyncPoint> snap) {
            store.clear();
            store.putAll(snap);
        }

        void releaseCurrentThreadLocks() {
            List<ReentrantLock> held = heldLocks.get();
            for (int i = held.size() - 1; i >= 0; i--) {
                ReentrantLock lock = held.get(i);
                if (lock.isHeldByCurrentThread()) {
                    lock.unlock();
                }
            }
            held.clear();
        }

        private void lockKey(ConversationKey key) {
            ReentrantLock lock = locks.computeIfAbsent(key, ignored -> new ReentrantLock());
            lock.lock();
            heldLocks.get().add(lock);
        }

        @Override
        public void updateReadSeq(String userId, String conversationId, long readSeq) {
            store.compute(new ConversationKey(userId, conversationId), (k, v) -> {
                UserConversationSyncPoint sp = v == null ? newSp(userId, conversationId) : v;
                sp.setReadSeq(Math.max(sp.getReadSeq(), readSeq));
                return sp;
            });
        }

        @Override
        public void updateMaxSeq(String userId, String conversationId, long maxSeq) {
            store.compute(new ConversationKey(userId, conversationId), (k, v) -> {
                UserConversationSyncPoint sp = v == null ? newSp(userId, conversationId) : v;
                sp.setMaxSeq(Math.max(sp.getMaxSeq(), maxSeq));
                return sp;
            });
        }

        @Override
        public long getMaxSeq(String userId, String conversationId) {
            UserConversationSyncPoint sp = store.get(new ConversationKey(userId, conversationId));
            return sp == null ? 0L : sp.getMaxSeq();
        }

        @Override
        public long getMinSeq(String userId, String conversationId) {
            UserConversationSyncPoint sp = store.get(new ConversationKey(userId, conversationId));
            return sp == null ? 0L : sp.getMinSeq();
        }

        @Override
        public void updateMinSeq(String userId, String conversationId, long minSeq) {
            store.compute(new ConversationKey(userId, conversationId), (k, v) -> {
                UserConversationSyncPoint sp = v == null ? newSp(userId, conversationId) : v;
                sp.setMinSeq(Math.max(sp.getMinSeq(), minSeq));
                return sp;
            });
        }

        @Override
        public long getDeletedSeq(String userId, String conversationId) {
            UserConversationSyncPoint sp = store.get(new ConversationKey(userId, conversationId));
            return sp == null ? 0L : sp.getDeletedSeq();
        }

        @Override
        public void updateDeletedSeq(String userId, String conversationId, long deletedSeq) {
            Runnable hook = onBeforeUpdateDeletedSeq;
            if (hook != null) {
                hook.run();
            }
            ConversationKey key = new ConversationKey(userId, conversationId);
            lockKey(key);
            store.compute(key, (k, v) -> {
                UserConversationSyncPoint sp = v == null ? newSp(userId, conversationId) : v;
                sp.setDeletedSeq(Math.max(sp.getDeletedSeq(), deletedSeq));
                return sp;
            });
        }

        @Override
        public long getReadSeq(String userId, String conversationId) {
            UserConversationSyncPoint sp = store.get(new ConversationKey(userId, conversationId));
            return sp == null ? 0L : sp.getReadSeq();
        }

        @Override
        public Map<String, Long> getReadSeqMap(String userId, List<String> conversationIds) {
            Map<String, Long> out = new LinkedHashMap<>();
            for (String id : conversationIds) {
                out.put(id, getReadSeq(userId, id));
            }
            return out;
        }

        @Override
        public Optional<UserConversationSyncPoint> find(String userId, String conversationId) {
            return Optional.ofNullable(store.get(new ConversationKey(userId, conversationId)))
                    .map(TransactionalSyncPointRepo::copySp);
        }

        @Override
        public List<UserConversationSyncPoint> findByIds(String userId, List<String> conversationIds) {
            List<UserConversationSyncPoint> out = new ArrayList<>();
            for (String id : conversationIds) {
                find(userId, id).ifPresent(out::add);
            }
            return out;
        }

        @Override
        public List<UserConversationSyncPoint> findByKeys(Collection<ConversationKey> keys) {
            List<UserConversationSyncPoint> out = new ArrayList<>();
            for (ConversationKey k : keys) {
                UserConversationSyncPoint sp = store.get(k);
                if (sp != null) {
                    out.add(copySp(sp));
                }
            }
            return out;
        }

        @Override
        public List<UserConversationSyncPoint> lockByKeys(Collection<ConversationKey> keys) {
            Runnable beforeHook = onBeforeLockByKeys;
            if (beforeHook != null) {
                beforeHook.run();
            }
            List<ConversationKey> sorted = new ArrayList<>(keys);
            sorted.sort(Comparator.comparing(ConversationKey::ownerUserId)
                    .thenComparing(ConversationKey::conversationId));
            List<UserConversationSyncPoint> out = new ArrayList<>(sorted.size());
            for (ConversationKey k : sorted) {
                lockKey(k);
                UserConversationSyncPoint sp = store.computeIfAbsent(
                        k, ignored -> newSp(k.ownerUserId(), k.conversationId()));
                out.add(copySp(sp));
            }
            Runnable afterHook = onAfterLockByKeysInsideTx;
            if (afterHook != null) {
                afterHook.run();
            }
            return out;
        }

        volatile Runnable beforeCheckpointCas;
        final Map<String, ViewRepairCheckpoint> checkpoints = new ConcurrentHashMap<>();
        final AtomicInteger scanCount = new AtomicInteger();
        final AtomicInteger checkpointWrites = new AtomicInteger();

        @Override
        public ViewRepairCheckpoint findViewRepairCheckpoint(String userId) {
            return checkpoints.getOrDefault(userId, new ViewRepairCheckpoint(0L, null, 0L));
        }

        @Override
        public List<UserConversationSyncPoint> findViewRepairPage(String userId, String after, int limit) {
            List<UserConversationSyncPoint> page = store.values().stream()
                    .filter(sp -> userId.equals(sp.getUserId()))
                    .filter(sp -> after == null || sp.getConversationId().compareTo(after) > 0)
                    .sorted(Comparator.comparing(UserConversationSyncPoint::getConversationId))
                    .limit(limit)
                    .map(TransactionalSyncPointRepo::copySp)
                    .toList();
            scanCount.addAndGet(page.size());
            return page;
        }

        @Override
        public synchronized boolean compareAndSetViewRepairCheckpoint(
                String userId, ViewRepairCheckpoint expected, String after, boolean wrapped) {
            if (beforeCheckpointCas != null) {
                beforeCheckpointCas.run();
            }
            if (!findViewRepairCheckpoint(userId).equals(expected)) {
                return false;
            }
            checkpoints.put(userId, new ViewRepairCheckpoint(
                    expected.generation() + (wrapped ? 1L : 0L), wrapped ? null : after, expected.revision() + 1L));
            checkpointWrites.incrementAndGet();
            return true;
        }

        @Override
        public List<UserConversationSyncPoint> findByUserId(String userId) {
            return store.values().stream()
                    .filter(sp -> userId.equals(sp.getUserId()))
                    .map(TransactionalSyncPointRepo::copySp)
                    .toList();
        }

        private static UserConversationSyncPoint newSp(String userId, String convId) {
            UserConversationSyncPoint sp = new UserConversationSyncPoint();
            sp.setId(userId + ":" + convId);
            sp.setUserId(userId);
            sp.setConversationId(convId);
            return sp;
        }

        private static UserConversationSyncPoint copySp(UserConversationSyncPoint s) {
            UserConversationSyncPoint c = newSp(s.getUserId(), s.getConversationId());
            c.setReadSeq(s.getReadSeq());
            c.setMaxSeq(s.getMaxSeq());
            c.setMinSeq(s.getMinSeq());
            c.setDeletedSeq(s.getDeletedSeq());
            return c;
        }
    }

    private static final class TransactionalVersionLogRepo implements ConversationVersionLogRepository {
        final Map<String, List<ConversationVersionLog>> logsByOwner = new ConcurrentHashMap<>();
        final Map<String, AtomicLong> versionByOwner = new ConcurrentHashMap<>();
        final AtomicBoolean failNextAppend = new AtomicBoolean(false);
        final AtomicBoolean failNextAppendBatch = new AtomicBoolean(false);

        record LogSnapshot(Map<String, List<ConversationVersionLog>> logs, Map<String, Long> versions) {
        }

        LogSnapshot snapshot() {
            Map<String, List<ConversationVersionLog>> logCopy = new HashMap<>();
            logsByOwner.forEach((k, v) -> logCopy.put(k, new ArrayList<>(v)));
            Map<String, Long> verCopy = new HashMap<>();
            versionByOwner.forEach((k, v) -> verCopy.put(k, v.get()));
            return new LogSnapshot(logCopy, verCopy);
        }

        void restore(LogSnapshot snap) {
            logsByOwner.clear();
            snap.logs.forEach((k, v) -> logsByOwner.put(k, new ArrayList<>(v)));
            versionByOwner.clear();
            snap.versions.forEach((k, v) -> versionByOwner.put(k, new AtomicLong(v)));
        }

        @Override
        public ConversationVersionLog append(
                String ownerUserId,
                String conversationId,
                ConversationVersionOperation operation) {
            if (failNextAppend.compareAndSet(true, false)) {
                throw new IllegalStateException("Injected version log append failure");
            }
            long version = versionByOwner.computeIfAbsent(ownerUserId, ignored -> new AtomicLong()).incrementAndGet();
            ConversationVersionLog log = new ConversationVersionLog();
            log.setId(ownerUserId + ":v:" + version);
            log.setOwnerUserId(ownerUserId);
            log.setVersionId("v");
            log.setVersion(version);
            log.setConversationId(conversationId);
            log.setOperation(operation);
            log.setCreatedAt(System.currentTimeMillis());
            logsByOwner.computeIfAbsent(ownerUserId, ignored -> new ArrayList<>()).add(log);
            return log;
        }

        @Override
        public void appendBatch(List<VersionLogEntry> entries) {
            if (failNextAppendBatch.compareAndSet(true, false)) {
                throw new IllegalStateException("Injected version log appendBatch failure");
            }
            for (VersionLogEntry entry : entries) {
                append(entry.ownerUserId(), entry.conversationId(), entry.operation());
            }
        }

        @Override
        public Optional<ConversationVersionLog> findLatest(String ownerUserId) {
            List<ConversationVersionLog> list = logsByOwner.get(ownerUserId);
            if (list == null || list.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(list.get(list.size() - 1));
        }

        @Override
        public Optional<ConversationVersionLog> findEarliest(String ownerUserId, String versionId) {
            List<ConversationVersionLog> list = logsByOwner.get(ownerUserId);
            if (list == null || list.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(list.get(0));
        }

        @Override
        public List<ConversationVersionLog> findAfter(String ownerUserId, String versionId, long version, int limit) {
            List<ConversationVersionLog> list = logsByOwner.get(ownerUserId);
            if (list == null) {
                return List.of();
            }
            return list.stream().filter(l -> l.getVersion() > version).limit(limit).toList();
        }

        int count(String ownerUserId, String conversationId, ConversationVersionOperation op) {
            return (int) logsByOwner.getOrDefault(ownerUserId, List.of()).stream()
                    .filter(l -> conversationId.equals(l.getConversationId()) && l.getOperation() == op)
                    .count();
        }
    }

    private static final class TransactionalGroupRepo implements GroupRepository {
        final Map<String, Group> store = new ConcurrentHashMap<>();

        Map<String, Group> snapshot() {
            Map<String, Group> copy = new HashMap<>();
            store.forEach((k, v) -> copy.put(k, copyGroup(v)));
            return copy;
        }

        void restore(Map<String, Group> snap) {
            store.clear();
            store.putAll(snap);
        }

        @Override
        public Optional<Group> findById(String groupId) {
            return Optional.ofNullable(store.get(groupId)).map(TransactionalGroupRepo::copyGroup);
        }

        @Override
        public List<Group> findByIds(List<String> groupIds) {
            List<Group> out = new ArrayList<>();
            for (String id : groupIds) {
                findById(id).ifPresent(out::add);
            }
            return out;
        }

        @Override
        public boolean exists(String groupId) {
            return store.containsKey(groupId);
        }

        @Override
        public void saveAll(List<Group> groups) {
            for (Group g : groups) {
                store.put(g.getGroupId(), copyGroup(g));
            }
        }

        @Override
        public void updateFields(String groupId, Map<String, Object> fields) {
            store.computeIfPresent(groupId, (k, g) -> {
                if (fields.containsKey("groupType")) {
                    g.setGroupType(GroupTypeEnum.fromCode((Integer) fields.get("groupType")));
                }
                return g;
            });
        }

        @Override
        public void updateStatus(String groupId, int status) {
            store.computeIfPresent(groupId, (k, g) -> {
                g.setStatus(GroupStatusEnum.fromCode(status));
                return g;
            });
        }

        @Override
        public boolean initializeMembershipVersion(String groupId) {
            Group g = store.get(groupId);
            if (g == null || g.getMembershipVersion() > 0L) {
                return false;
            }
            g.setMembershipVersion(1L);
            return true;
        }

        @Override
        public long incrementMembershipVersion(String groupId) {
            Group g = store.get(groupId);
            if (g == null) {
                return 0L;
            }
            g.setMembershipVersion(g.getMembershipVersion() + 1L);
            return g.getMembershipVersion();
        }

        @Override
        public List<Group> pageByKeyword(String keyword, int limit, int offset) {
            return List.of();
        }

        @Override
        public long countByKeyword(String keyword) {
            return 0L;
        }

        @Override
        public List<String> findJoinSortedGroupIds(List<String> groupIds) {
            return groupIds;
        }

        @Override
        public List<Group> pageJoinedGroups(List<String> groupIds, String keyword, int limit, int offset) {
            return List.of();
        }

        private static Group copyGroup(Group s) {
            Group g = new Group();
            g.setGroupId(s.getGroupId());
            g.setGroupName(s.getGroupName());
            g.setStatus(s.getStatus());
            g.setGroupType(s.getGroupType());
            g.setNeedVerification(s.getNeedVerification());
            g.setCreateTime(s.getCreateTime());
            g.setMembershipVersion(s.getMembershipVersion());
            return g;
        }
    }

    private static final class TransactionalGroupMemberRepo implements GroupMemberRepository {
        final Map<String, Map<String, GroupMember>> store = new ConcurrentHashMap<>();

        Map<String, Map<String, GroupMember>> snapshot() {
            Map<String, Map<String, GroupMember>> copy = new HashMap<>();
            store.forEach((g, m) -> copy.put(g, new ConcurrentHashMap<>(m)));
            return copy;
        }

        void restore(Map<String, Map<String, GroupMember>> snap) {
            store.clear();
            store.putAll(snap);
        }

        @Override
        public List<String> findMemberUserIds(String groupId) {
            return new ArrayList<>(store.getOrDefault(groupId, Map.of()).keySet());
        }

        @Override
        public List<String> findGroupIdsByUserId(String userId) {
            List<String> out = new ArrayList<>();
            store.forEach((g, m) -> {
                if (m.containsKey(userId)) {
                    out.add(g);
                }
            });
            return out;
        }

        @Override
        public Optional<GroupMember> findByGroupAndUser(String groupId, String userId) {
            return Optional.ofNullable(store.getOrDefault(groupId, Map.of()).get(userId));
        }

        @Override
        public List<GroupMember> findByGroupId(String groupId) {
            return new ArrayList<>(store.getOrDefault(groupId, Map.of()).values());
        }

        @Override
        public List<GroupMember> find(String groupId, List<String> userIds) {
            Map<String, GroupMember> map = store.getOrDefault(groupId, Map.of());
            List<GroupMember> out = new ArrayList<>();
            for (String uid : userIds) {
                GroupMember m = map.get(uid);
                if (m != null) {
                    out.add(m);
                }
            }
            return out;
        }

        @Override
        public boolean existsByGroupAndUser(String groupId, String userId) {
            return store.getOrDefault(groupId, Map.of()).containsKey(userId);
        }

        @Override
        public long countByGroupId(String groupId) {
            return store.getOrDefault(groupId, Map.of()).size();
        }

        @Override
        public void saveAll(List<GroupMember> members) {
            for (GroupMember m : members) {
                store.computeIfAbsent(m.getGroupId(), ignored -> new ConcurrentHashMap<>()).put(m.getUserId(), m);
            }
        }

        @Override
        public Optional<GroupMember> findOwner(String groupId) {
            return store.getOrDefault(groupId, Map.of()).values().stream()
                    .filter(m -> m.getRoleLevel() == GroupMemberRoleEnum.OWNER)
                    .findFirst();
        }

        @Override
        public List<GroupMember> findInGroups(String userId, List<String> groupIds) {
            List<GroupMember> out = new ArrayList<>();
            for (String gid : groupIds) {
                GroupMember m = store.getOrDefault(gid, Map.of()).get(userId);
                if (m != null) {
                    out.add(m);
                }
            }
            return out;
        }

        @Override
        public List<String> findManagedGroupIds(String userId) {
            return List.of();
        }

        @Override
        public List<GroupMember> findByGroupIdAndRole(String groupId, int roleLevel) {
            return List.of();
        }

        @Override
        public List<String> findRoleUserIds(String groupId, int roleLevel) {
            return List.of();
        }

        @Override
        public List<GroupMember> searchMembers(String keyword, String groupId, int limit, int offset) {
            return List.of();
        }

        @Override
        public void updateFields(String groupId, String userId, Map<String, Object> fields) {
        }

        @Override
        public void updateRoleLevel(String groupId, String userId, int roleLevel) {
        }

        @Override
        public void remove(String groupId, String userId) {
            removeAll(groupId, List.of(userId));
        }

        @Override
        public void removeAll(String groupId, List<String> userIds) {
            Map<String, GroupMember> map = store.get(groupId);
            if (map != null) {
                userIds.forEach(map::remove);
            }
        }
    }

    private static final class TransactionalGroupEpochRepo implements GroupMemberEpochRepository {
        final List<GroupMemberEpoch> epochs = new ArrayList<>();

        List<GroupMemberEpoch> snapshot() {
            return new ArrayList<>(epochs);
        }

        void restore(List<GroupMemberEpoch> snap) {
            epochs.clear();
            epochs.addAll(snap);
        }

        List<GroupMemberEpoch> epochsOf(String groupId, String userId) {
            return epochs.stream()
                    .filter(e -> groupId.equals(e.getGroupId()) && userId.equals(e.getUserId()))
                    .toList();
        }

        @Override
        public void saveBaseline(List<GroupMemberEpoch> baseline) {
            epochs.addAll(baseline);
        }

        @Override
        public void openAll(List<GroupMemberEpoch> newEpochs) {
            epochs.addAll(newEpochs);
        }

        @Override
        public void closeAll(String groupId, List<String> userIds, long leftVersionExclusive) {
            Set<String> targets = new HashSet<>(userIds);
            for (GroupMemberEpoch e : epochs) {
                if (groupId.equals(e.getGroupId())
                        && targets.contains(e.getUserId())
                        && e.getLeftVersionExclusive() == Long.MAX_VALUE) {
                    e.setLeftVersionExclusive(leftVersionExclusive);
                }
            }
        }

        @Override
        public List<GroupMemberEpoch> findForUser(String userId, List<String> groupIds) {
            if (userId == null || userId.isBlank() || groupIds == null || groupIds.isEmpty()) {
                return List.of();
            }
            return epochs.stream()
                    .filter(e -> userId.equals(e.getUserId()) && groupIds.contains(e.getGroupId()))
                    .sorted(Comparator.comparing(GroupMemberEpoch::getGroupId)
                            .thenComparingLong(GroupMemberEpoch::getJoinedVersion))
                    .toList();
        }

        @Override
        public List<GroupMemberEpoch> findPage(
                String groupId,
                long snapshotVersion,
                long afterJoinedVersion,
                String afterUserId,
                String afterEpochId,
                int limit) {
            return List.of();
        }
    }

    private static final class InMemoryStateStore implements ConversationStateStore {
        volatile boolean failHotBatch;
        final Map<String, Long> convMaxSeq = new ConcurrentHashMap<>();
        final Map<String, Long> userMaxSeq = new ConcurrentHashMap<>();
        final Map<String, Long> userReadSeq = new ConcurrentHashMap<>();
        final Map<String, String> viewReady = new ConcurrentHashMap<>();
        final AtomicInteger failNextInvalidateCount = new AtomicInteger(0);
        final AtomicBoolean failAllRedisWrites = new AtomicBoolean(false);
        final AtomicBoolean simulatePostCommitCrashSkipInvalidate = new AtomicBoolean(false);

        void forceReadyToken(String convId, String token) {
            if (token == null) {
                viewReady.remove(convId);
            } else {
                viewReady.put(convId, token);
            }
        }

        void evictViewReadyKey(String convId) {
            viewReady.remove(convId);
        }

        @Override
        public void setConversationMaxSeq(String conversationId, long seq) {
            convMaxSeq.put(conversationId, seq);
        }

        @Override
        public Long getConversationMaxSeq(String conversationId) {
            return convMaxSeq.get(conversationId);
        }

        @Override
        public void setUserMaxSeq(String userId, String conversationId, long seq) {
            userMaxSeq.put(userId + "\0" + conversationId, seq);
        }

        @Override
        public void advanceUserMaxSeq(
                String userId, String conversationId, long maxSeq, long minBatchSeq, List<Long> unreadSeqs) {
            userMaxSeq.merge(userId + "\0" + conversationId, maxSeq, Math::max);
        }

        @Override
        public Long getUserMaxSeq(String userId, String conversationId) {
            return userMaxSeq.get(userId + "\0" + conversationId);
        }

        @Override
        public Map<String, Long> getUserMaxSeqBatch(String userId, List<String> conversationIds) {
            if (failHotBatch) {
                throw new IllegalStateException("hot batch unavailable");
            }
            Map<String, Long> out = new LinkedHashMap<>();
            for (String convId : conversationIds) {
                Long v = getUserMaxSeq(userId, convId);
                if (v != null) {
                    out.put(convId, v);
                }
            }
            return out;
        }

        @Override
        public void setUserReadSeq(String userId, String conversationId, long readSeq) {
            userReadSeq.put(userId + "\0" + conversationId, readSeq);
        }

        @Override
        public Long getUserReadSeq(String userId, String conversationId) {
            return userReadSeq.get(userId + "\0" + conversationId);
        }

        @Override
        public ReadState advanceReadState(
                String userId, String conversationId, long requestedReadSeq,
                long knownReadSeq, long knownMaxSeq) {
            return new ReadState(requestedReadSeq, 0, false);
        }

        @Override
        public ReadState advanceReadState(
                String userId, String conversationId, long requestedReadSeq,
                long knownReadSeq, long knownMaxSeq, Integer exactUnread) {
            return new ReadState(requestedReadSeq, 0, false);
        }

        @Override
        public int getUnread(String userId, String conversationId) {
            return 0;
        }

        @Override
        public void incrementUnread(String userId, String conversationId) {
        }

        @Override
        public void invalidateUnread(String userId, String conversationId) {
        }

        @Override
        public void setUnread(String userId, String conversationId, int unreadCount) {
        }

        @Override
        public String getConversationViewReadyToken(String conversationId) {
            return viewReady.get(conversationId);
        }

        @Override
        public String claimConversationViewProbeTokenIfAbsent(String conversationId) {
            return viewReady.computeIfAbsent(conversationId, ignored -> VIEW_PENDING_PROBE_PREFIX + UUID.randomUUID());
        }

        @Override
        public boolean markConversationViewReadyIfUnchanged(
                String conversationId,
                String expectedToken,
                String readyValue) {
            synchronized (viewReady) {
                String current = viewReady.get(conversationId);
                if (readyValue.equals(current)) {
                    return true;
                }
                if (current != null && current.startsWith(VIEW_DELETE_PENDING_PREFIX)) {
                    return false;
                }
                if (expectedToken == null) {
                    if (current != null) {
                        return false;
                    }
                    viewReady.put(conversationId, readyValue);
                    return true;
                }
                if (!expectedToken.equals(current)) {
                    return false;
                }
                viewReady.put(conversationId, readyValue);
                return true;
            }
        }

        @Override
        public void markConversationViewDeletePending(String conversationId) {
            if (failAllRedisWrites.get()) {
                throw new IllegalStateException("Injected Redis outage during pre-delete pending marker");
            }
            viewReady.put(conversationId, VIEW_DELETE_PENDING_PREFIX + UUID.randomUUID());
        }

        @Override
        public void invalidateConversationViewReady(String conversationId) {
            if (simulatePostCommitCrashSkipInvalidate.get()) {
                return;
            }
            if (failAllRedisWrites.get()) {
                throw new IllegalStateException("Injected continuous Redis outage during invalidate");
            }
            if (failNextInvalidateCount.getAndUpdate(v -> v > 0 ? v - 1 : 0) > 0) {
                throw new IllegalStateException("Injected transient Redis failure during invalidate");
            }
            viewReady.put(conversationId, VIEW_DELETED_PREFIX + UUID.randomUUID());
        }
    }
}
