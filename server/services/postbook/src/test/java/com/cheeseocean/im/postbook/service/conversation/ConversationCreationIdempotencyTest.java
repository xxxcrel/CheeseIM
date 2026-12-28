package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.api.business.domain.ConversationVersionLog;
import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.common.api.dto.conversation.EnsureSingleConversationRequest;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.core.business.repository.ConversationDeliveryPreferenceRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.business.transaction.PersistenceTransactionExecutor;
import com.cheeseocean.im.common.core.cache.CacheRegion;
import com.cheeseocean.im.common.core.cache.CacheStore;
import com.cheeseocean.im.common.core.cache.PostCommitCacheInvalidator;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.postbook.service.permission.ConversationPermissionServiceImpl;
import com.cheeseocean.im.postbook.service.permission.ConversationPermissionServiceTestFactory;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P0-02 会话创建并发幂等性、事务/缓存提交边界、单侧补齐及删后/清空旧重放保护测试。
 *
 * @author xxxcrel
 */
class ConversationCreationIdempotencyTest {

    @Test
    void concurrentSingleChatCreationShouldAppendExactlyOneInsertVersionLogPerParticipant() throws Exception {
        CountDownLatch bothEntered = new CountDownLatch(2);
        InMemoryUserConversationRepository convRepo = new InMemoryUserConversationRepository(bothEntered, null);
        InMemoryVersionLogRepository logRepo = new InMemoryVersionLogRepository();
        Fixture f = new Fixture(convRepo, logRepo);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> f1 = pool.submit(() -> f.service.ensureSingleChatConversations(
                    List.of(ensureReq("u1", "u2", "s:u1:u2", 2L))));
            Future<?> f2 = pool.submit(() -> f.service.ensureSingleChatConversations(
                    List.of(ensureReq("u2", "u1", "s:u1:u2", 2L))));
            f1.get(5, TimeUnit.SECONDS);
            f2.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertNotNull(convRepo.findOne("u1", "s:u1:u2"));
        assertNotNull(convRepo.findOne("u2", "s:u1:u2"));
        assertEquals(1, logRepo.countLogs("u1", "s:u1:u2", ConversationVersionOperation.INSERT));
        assertEquals(1, logRepo.countLogs("u2", "s:u1:u2", ConversationVersionOperation.INSERT));
    }

    @Test
    void concurrentGroupChatCreationShouldAppendExactlyOneInsertVersionLogPerMember() throws Exception {
        CountDownLatch bothChecked = new CountDownLatch(2);
        InMemoryUserConversationRepository convRepo = new InMemoryUserConversationRepository(null, bothChecked);
        InMemoryVersionLogRepository logRepo = new InMemoryVersionLogRepository();
        Fixture f = new Fixture(convRepo, logRepo);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> f1 = pool.submit(() -> f.service.ensureGroupChatConversations(
                    "crew", "g:crew", List.of("u1", "u2", "u3"), 2L));
            Future<?> f2 = pool.submit(() -> f.service.ensureGroupChatConversations(
                    "crew", "g:crew", List.of("u1", "u2", "u3"), 2L));
            f1.get(5, TimeUnit.SECONDS);
            f2.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        for (String member : List.of("u1", "u2", "u3")) {
            assertNotNull(convRepo.findOne(member, "g:crew"));
            assertEquals(1, logRepo.countLogs(member, "g:crew", ConversationVersionOperation.INSERT));
        }
    }

    @Test
    void ensureSingleChatShouldFastPathWhenAllExistAndPreserveExistingSettingsOnSingleSidedRepair() {
        InMemoryUserConversationRepository convRepo = new InMemoryUserConversationRepository(null, null);
        InMemoryVersionLogRepository logRepo = new InMemoryVersionLogRepository();
        Fixture f = new Fixture(convRepo, logRepo);

        UserConversation existingU1 = new UserConversation();
        existingU1.setOwnerUserId("u1");
        existingU1.setConversationId("s:u1:u2");
        existingU1.setChatType(ChatType.PRIVATE.getCode());
        existingU1.setTargetId("u2");
        existingU1.setPinned(true);
        existingU1.setReceiveOpt(ReceiveOption.DO_NOT_DISTURB.getCode());
        existingU1.setAttachedInfo("{\"draft\":\"keep me\"}");
        convRepo.saveAll(List.of(existingU1));

        Set<String> firstConfirmed = f.service.ensureSingleChatConversations(List.of(
                ensureReq("u1", "u2", "s:u1:u2", 5L)));
        assertEquals(Set.of("s:u1:u2"), firstConfirmed);
        assertEquals(1, f.txCount.get());
        assertEquals(0, logRepo.countLogs("u1", "s:u1:u2", ConversationVersionOperation.INSERT),
                "已存在侧不得追加重复 INSERT 日志");
        assertEquals(1, logRepo.countLogs("u2", "s:u1:u2", ConversationVersionOperation.INSERT));
        UserConversation u1After = convRepo.findOne("u1", "s:u1:u2");
        assertTrue(u1After.isPinned());
        assertEquals(ReceiveOption.DO_NOT_DISTURB.getCode(), u1After.getReceiveOpt());
        assertEquals("{\"draft\":\"keep me\"}", u1After.getAttachedInfo());

        // 双方均已存在时，再次 ensure 应零事务快速返回。
        Set<String> secondConfirmed = f.service.ensureSingleChatConversations(List.of(
                ensureReq("u1", "u2", "s:u1:u2", 6L)));
        assertEquals(Set.of("s:u1:u2"), secondConfirmed);
        assertEquals(1, f.txCount.get(), "双方已存在时不得再开写事务");
        assertEquals(1, logRepo.countLogs("u2", "s:u1:u2", ConversationVersionOperation.INSERT));
    }

    @Test
    void deleteConversationShouldBlockOldReplayResurrectionAndAllowNewMessageRecreation() {
        InMemoryUserConversationRepository convRepo = new InMemoryUserConversationRepository(null, null);
        InMemoryVersionLogRepository logRepo = new InMemoryVersionLogRepository();
        Fixture f = new Fixture(convRepo, logRepo);

        // 首次消息 seq=2 建好双方会话，并模拟热状态已推进至 seq=10（即使异步 syncPoint 尚未刷库）。
        f.service.ensureSingleChatConversations(List.of(ensureReq("u1", "u2", "s:u1:u2", 2L)));
        when(f.stateStore.getUserMaxSeq("u2", "s:u1:u2")).thenReturn(10L);

        // u2 主动删除会话：单调落盘 deleted_seq=10（绝不污染 sync_point.max_seq）并失效 conv:view_ready。
        f.service.deleteConversation("u2", "s:u1:u2");
        assertNull(convRepo.findOne("u2", "s:u1:u2"));
        assertNotNull(convRepo.findOne("u1", "s:u1:u2"));
        assertEquals(10L, f.syncPoints.getDeletedSeq("u2", "s:u1:u2"));
        assertEquals(0L, f.syncPoints.getMaxSeq("u2", "s:u1:u2"));
        verify(f.stateStore).invalidateConversationViewReady("s:u1:u2");

        // 删除前旧消息 seq=5 与 seq=10 重放：不得复活 u2 会话，也不得返回就绪。
        assertTrue(f.service.ensureSingleChatConversations(List.of(ensureReq("u1", "u2", "s:u1:u2", 5L))).isEmpty());
        assertTrue(f.service.ensureSingleChatConversations(List.of(ensureReq("u1", "u2", "s:u1:u2", 10L))).isEmpty());
        assertNull(convRepo.findOne("u2", "s:u1:u2"));
        assertEquals(1, logRepo.countLogs("u2", "s:u1:u2", ConversationVersionOperation.INSERT));

        // 删除后真正新消息 seq=11 到达：仅补建 u2 并追加一次 INSERT 日志，u1 不受影响。
        assertEquals(
                Set.of("s:u1:u2"),
                f.service.ensureSingleChatConversations(List.of(ensureReq("u1", "u2", "s:u1:u2", 11L))));
        assertNotNull(convRepo.findOne("u2", "s:u1:u2"));
        assertEquals(1, logRepo.countLogs("u1", "s:u1:u2", ConversationVersionOperation.INSERT));
        assertEquals(2, logRepo.countLogs("u2", "s:u1:u2", ConversationVersionOperation.INSERT));
    }

    @Test
    void clearedHistoryMinSeqShouldPreventOldReplayResurrectionAndPreserveClearBoundary() {
        InMemoryUserConversationRepository convRepo = new InMemoryUserConversationRepository(null, null);
        InMemoryVersionLogRepository logRepo = new InMemoryVersionLogRepository();
        Fixture f = new Fixture(convRepo, logRepo);

        f.service.ensureSingleChatConversations(List.of(ensureReq("u1", "u2", "s:u1:u2", 2L)));
        f.syncPoints.updateMinSeq("u2", "s:u1:u2", 10L);

        // 清空历史但未删会话：旧消息 seq=5 重放不破坏 minSeq、不写额外 INSERT 日志。
        assertEquals(
                Set.of("s:u1:u2"),
                f.service.ensureSingleChatConversations(List.of(ensureReq("u1", "u2", "s:u1:u2", 5L))));
        assertEquals(10L, f.syncPoints.getMinSeq("u2", "s:u1:u2"));
        assertEquals(1, logRepo.countLogs("u2", "s:u1:u2", ConversationVersionOperation.INSERT));

        // 清空后又删除会话：旧消息 seq=5 重放同样不得复活。
        f.service.deleteConversation("u2", "s:u1:u2");
        assertTrue(f.service.ensureSingleChatConversations(List.of(ensureReq("u1", "u2", "s:u1:u2", 5L))).isEmpty());
        assertNull(convRepo.findOne("u2", "s:u1:u2"));
        assertEquals(10L, f.syncPoints.getMinSeq("u2", "s:u1:u2"));
    }

    @Test
    void ensureGroupConversationsShouldRepairMissingMembersAndRespectDeletedMemberWatermark() {
        InMemoryUserConversationRepository convRepo = new InMemoryUserConversationRepository(null, null);
        InMemoryVersionLogRepository logRepo = new InMemoryVersionLogRepository();
        Fixture f = new Fixture(convRepo, logRepo);

        f.service.ensureGroupChatConversations("crew", "g:crew", List.of("u1", "u2"), 1L);
        when(f.stateStore.getUserMaxSeq("u2", "g:crew")).thenReturn(20L);
        f.service.deleteConversation("u2", "g:crew");

        // 旧消息 seq=15 重放：仅补建从未拥有的 u3，不复活已删除的 u2，返回 false（非全员就绪）。
        boolean readyAfterOldReplay = f.service.ensureGroupChatConversations(
                "crew", "g:crew", List.of("u1", "u2", "u3"), 15L);
        assertFalse(readyAfterOldReplay);
        assertNotNull(convRepo.findOne("u1", "g:crew"));
        assertNull(convRepo.findOne("u2", "g:crew"));
        assertNotNull(convRepo.findOne("u3", "g:crew"));
        assertEquals(1, logRepo.countLogs("u1", "g:crew", ConversationVersionOperation.INSERT));
        assertEquals(1, logRepo.countLogs("u3", "g:crew", ConversationVersionOperation.INSERT));

        // 新消息 seq=21 到达：补建 u2 并返回 true。
        boolean readyAfterNewMsg = f.service.ensureGroupChatConversations(
                "crew", "g:crew", List.of("u1", "u2", "u3"), 21L);
        assertTrue(readyAfterNewMsg);
        assertNotNull(convRepo.findOne("u2", "g:crew"));
        assertEquals(2, logRepo.countLogs("u2", "g:crew", ConversationVersionOperation.INSERT));
    }

    @Test
    void abortedCreationTransactionMustNotEvictCaches() {
        InMemoryUserConversationRepository convRepo = new InMemoryUserConversationRepository(null, null);
        ConversationVersionLogRepository failingLogs = mock(ConversationVersionLogRepository.class);
        org.mockito.Mockito.doThrow(new IllegalStateException("version log tx failed"))
                .when(failingLogs).appendBatch(any());
        Fixture f = new Fixture(convRepo, failingLogs);

        assertThrows(IllegalStateException.class,
                () -> f.service.ensureSingleChatConversations(List.of(ensureReq("u1", "u2", "s:u1:u2", 2L))));
        verify(f.detailCache, never()).evict(anyString());
        verify(f.idsCache, never()).evict(anyString());
    }

    @Test
    void leaveGroupAndRejoinShouldEnforceLiveMembershipAndIdempotentRejoinViewCreation() {
        InMemoryUserConversationRepository convRepo = new InMemoryUserConversationRepository(null, null);
        InMemoryVersionLogRepository logRepo = new InMemoryVersionLogRepository();
        Fixture f = new Fixture(convRepo, logRepo);

        // 入群建会话并确认成员可见。
        when(f.groupMembers.existsByGroupAndUser("crew", "u2")).thenReturn(true);
        when(f.groupMembers.findInGroups("u2", List.of("crew"))).thenReturn(List.of());
        ConversationViewCache.EvictPlan initPlan = new ConversationViewCache.EvictPlan();
        f.mutationService.createGroupConversationsInCurrentTransaction("crew", "g:crew", List.of("u1", "u2"), initPlan);
        assertNotNull(f.service.getConversation("u2", "g:crew"));
        assertEquals(List.of("g:crew"), f.service.getConversationIds("u2"));
        assertEquals(1, logRepo.countLogs("u2", "g:crew", ConversationVersionOperation.INSERT));

        // 退群后：即便旧视图行仍在库中，实时成员权限过滤立即不可见。
        when(f.groupMembers.existsByGroupAndUser("crew", "u2")).thenReturn(false);
        assertNull(f.service.getConversation("u2", "g:crew"));
        assertTrue(f.service.getConversationIds("u2").isEmpty());

        // 重新入群：若旧视图仍在则幂等不重复写 INSERT 日志；若退群期间曾删除过会话则补建并写 1 条新 INSERT 日志。
        when(f.groupMembers.existsByGroupAndUser("crew", "u2")).thenReturn(true);
        f.mutationService.createGroupConversationsInCurrentTransaction(
                "crew", "g:crew", List.of("u2"), new ConversationViewCache.EvictPlan());
        assertEquals(1, logRepo.countLogs("u2", "g:crew", ConversationVersionOperation.INSERT));
        assertNotNull(f.service.getConversation("u2", "g:crew"));

        f.service.deleteConversation("u2", "g:crew");
        assertNull(f.service.getConversation("u2", "g:crew"));
        f.mutationService.createGroupConversationsInCurrentTransaction(
                "crew", "g:crew", List.of("u2"), new ConversationViewCache.EvictPlan());
        assertNotNull(f.service.getConversation("u2", "g:crew"));
        assertEquals(2, logRepo.countLogs("u2", "g:crew", ConversationVersionOperation.INSERT));
    }

    @Test
    void ensureNotificationConversationShouldCreateOnlyReceiverViewIdempotently() {
        InMemoryUserConversationRepository convRepo = new InMemoryUserConversationRepository(null, null);
        InMemoryVersionLogRepository logRepo = new InMemoryVersionLogRepository();
        Fixture f = new Fixture(convRepo, logRepo);

        EnsureSingleConversationRequest req = new EnsureSingleConversationRequest();
        req.setSenderId("sys-bot");
        req.setReceiverId("u2");
        req.setConversationId("n:sys-bot:u2");
        req.setConversationType(ChatType.NOTIFICATION.getCode());
        req.setTriggerSeq(3L);

        assertEquals(Set.of("n:sys-bot:u2"), f.service.ensureSingleChatConversations(List.of(req)));
        assertNull(convRepo.findOne("sys-bot", "n:sys-bot:u2"), "通知会话不得为发送方创建视图");
        UserConversation receiverView = convRepo.findOne("u2", "n:sys-bot:u2");
        assertNotNull(receiverView);
        assertEquals(ChatType.NOTIFICATION.getCode(), receiverView.getChatType());
        assertEquals("sys-bot", receiverView.getTargetId());
        assertEquals(0, logRepo.countLogs("sys-bot", "n:sys-bot:u2", ConversationVersionOperation.INSERT));
        assertEquals(1, logRepo.countLogs("u2", "n:sys-bot:u2", ConversationVersionOperation.INSERT));

        // 重复触发保持零写事务与单条 INSERT 日志。
        req.setTriggerSeq(4L);
        assertEquals(Set.of("n:sys-bot:u2"), f.service.ensureSingleChatConversations(List.of(req)));
        assertEquals(1, f.txCount.get());
        assertEquals(1, logRepo.countLogs("u2", "n:sys-bot:u2", ConversationVersionOperation.INSERT));
    }

    private static EnsureSingleConversationRequest ensureReq(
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

    private static final class Fixture {
        final InMemorySyncPointRepository syncPoints = new InMemorySyncPointRepository();
        final ConversationStateStore stateStore = mock(ConversationStateStore.class);
        final GroupMemberRepository groupMembers = mock(GroupMemberRepository.class);
        final GroupRepository groupRepository = mock(GroupRepository.class);
        final CacheRegion<UserConversation> detailCache;
        final CacheRegion<List<String>> idsCache;
        final AtomicInteger txCount = new AtomicInteger();
        final ConversationViewCache viewCache;
        final ConversationSettingsMutationService mutationService;
        final ConversationServiceImpl service;

        @SuppressWarnings({"rawtypes", "unchecked"})
        Fixture(UserConversationRepository convRepo, ConversationVersionLogRepository logRepo) {
            CacheStore cacheStore = mock(CacheStore.class);
            this.detailCache = mock(CacheRegion.class);
            this.idsCache = mock(CacheRegion.class);
            CacheRegion<List<String>> otherListRegion = mock(CacheRegion.class);
            when(cacheStore.region(anyString(), any(Class.class), any())).thenReturn(detailCache);
            when(cacheStore.listRegion(anyString(), any(Class.class), any())).thenAnswer(inv -> {
                String prefix = inv.getArgument(0);
                return "im:conv:ids:".equals(prefix) ? idsCache : otherListRegion;
            });
            when(detailCache.getOrLoad(anyString(), any())).thenAnswer(inv -> {
                java.util.function.Supplier<UserConversation> loader = inv.getArgument(1);
                return loader.get();
            });
            PersistenceTransactionExecutor tx = action -> {
                txCount.incrementAndGet();
                action.run();
            };
            ConversationPermissionServiceImpl permission =
                    ConversationPermissionServiceTestFactory.create(groupMembers);
            ConversationDeliveryPreferenceRepository prefRepo = mock(ConversationDeliveryPreferenceRepository.class);
            this.viewCache = new ConversationViewCache(
                    convRepo, prefRepo, cacheStore, permission, PostCommitCacheInvalidator.manual());
            this.mutationService = new ConversationSettingsMutationService(
                    convRepo, logRepo, prefRepo, syncPoints, groupRepository,
                    stateStore, permission, tx, viewCache);
            this.service = new ConversationServiceImpl(
                    viewCache, mutationService, convRepo, logRepo, permission);
        }
    }

    static final class InMemoryUserConversationRepository implements UserConversationRepository {

        private final ConcurrentHashMap<String, UserConversation> store = new ConcurrentHashMap<>();
        private final CountDownLatch insertBarrier;
        private final CountDownLatch findExistingBarrier;

        InMemoryUserConversationRepository(CountDownLatch insertBarrier, CountDownLatch findExistingBarrier) {
            this.insertBarrier = insertBarrier;
            this.findExistingBarrier = findExistingBarrier;
        }

        @Override
        public boolean createIfAbsent(UserConversation conversation) {
            if (conversation == null) {
                return false;
            }
            if (insertBarrier != null) {
                insertBarrier.countDown();
                try {
                    insertBarrier.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            return store.putIfAbsent(
                    key(conversation.getOwnerUserId(), conversation.getConversationId()),
                    copy(conversation)) == null;
        }

        @Override
        public List<ConversationKey> createIfAbsentBatch(List<UserConversation> conversations) {
            if (conversations == null || conversations.isEmpty()) {
                return List.of();
            }
            List<ConversationKey> inserted = new ArrayList<>();
            for (UserConversation c : conversations) {
                if (createIfAbsent(c)) {
                    inserted.add(new ConversationKey(c.getOwnerUserId(), c.getConversationId()));
                }
            }
            return inserted;
        }

        @Override
        public Set<ConversationKey> findExistingKeys(Collection<ConversationKey> keys) {
            if (keys == null || keys.isEmpty()) {
                return Set.of();
            }
            Set<ConversationKey> existing = new LinkedHashSet<>();
            for (ConversationKey k : keys) {
                if (k != null && store.containsKey(key(k.ownerUserId(), k.conversationId()))) {
                    existing.add(k);
                }
            }
            return existing;
        }

        @Override
        public void saveAll(List<UserConversation> conversations) {
            if (conversations == null) {
                return;
            }
            for (UserConversation c : conversations) {
                store.put(key(c.getOwnerUserId(), c.getConversationId()), copy(c));
            }
        }

        @Override
        public void updateFields(String ownerUserId, String conversationId, Map<String, Object> fields) {
            UserConversation existing = store.get(key(ownerUserId, conversationId));
            if (existing == null || fields == null) {
                return;
            }
            if (fields.containsKey("pinned")) {
                existing.setPinned(Boolean.TRUE.equals(fields.get("pinned")));
            }
            if (fields.containsKey("receiveOpt")) {
                existing.setReceiveOpt(((Number) fields.get("receiveOpt")).intValue());
            }
            if (fields.containsKey("attachedInfo")) {
                existing.setAttachedInfo((String) fields.get("attachedInfo"));
            }
        }

        @Override
        public void updateBatchFields(List<String> ownerUserIds, String conversationId, Map<String, Object> fields) {
            for (String owner : ownerUserIds) {
                updateFields(owner, conversationId, fields);
            }
        }

        @Override
        public void delete(String ownerUserId, String conversationId) {
            store.remove(key(ownerUserId, conversationId));
        }

        @Override
        public UserConversation findOne(String ownerUserId, String conversationId) {
            UserConversation found = store.get(key(ownerUserId, conversationId));
            return found == null ? null : copy(found);
        }

        @Override
        public List<UserConversation> findAll(String ownerUserId) {
            return store.values().stream()
                    .filter(c -> ownerUserId.equals(c.getOwnerUserId()))
                    .sorted(Comparator.comparingLong(UserConversation::getUpdatedAt).reversed())
                    .map(InMemoryUserConversationRepository::copy)
                    .toList();
        }

        @Override
        public List<UserConversation> findByIds(String ownerUserId, List<String> conversationIds) {
            List<UserConversation> result = new ArrayList<>();
            for (String id : conversationIds) {
                UserConversation found = store.get(key(ownerUserId, id));
                if (found != null) {
                    result.add(copy(found));
                }
            }
            return result;
        }

        @Override
        public List<String> findConversationIds(String ownerUserId) {
            return store.values().stream()
                    .filter(c -> ownerUserId.equals(c.getOwnerUserId()))
                    .map(UserConversation::getConversationId)
                    .toList();
        }

        @Override
        public List<String> findExistingOwnerUserIds(List<String> ownerUserIds, String conversationId) {
            List<String> found = new ArrayList<>();
            for (String owner : ownerUserIds) {
                if (store.containsKey(key(owner, conversationId))) {
                    found.add(owner);
                }
            }
            if (findExistingBarrier != null) {
                findExistingBarrier.countDown();
                try {
                    findExistingBarrier.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            return found;
        }

        @Override
        public List<String> findNotNotifyConversationIds(String ownerUserId) {
            return List.of();
        }

        @Override
        public List<String> findPinnedConversationIds(String ownerUserId) {
            return List.of();
        }

        private static String key(String owner, String convId) {
            return owner + "\0" + convId;
        }

        private static UserConversation copy(UserConversation src) {
            UserConversation c = new UserConversation();
            c.setOwnerUserId(src.getOwnerUserId());
            c.setConversationId(src.getConversationId());
            c.setChatType(src.getChatType());
            c.setTargetId(src.getTargetId());
            c.setReceiveOpt(src.getReceiveOpt());
            c.setUnreadCount(src.getUnreadCount());
            c.setPinned(src.isPinned());
            c.setAttachedInfo(src.getAttachedInfo());
            c.setGroupAtType(src.getGroupAtType());
            c.setAutoCleanup(src.isAutoCleanup());
            c.setCleanupCycle(src.getCleanupCycle());
            c.setLatestCleanupTime(src.getLatestCleanupTime());
            c.setCreatedAt(src.getCreatedAt());
            c.setUpdatedAt(src.getUpdatedAt());
            return c;
        }
    }

    static final class InMemorySyncPointRepository implements UserConversationSyncPointRepository {

        private final ConcurrentHashMap<String, UserConversationSyncPoint> store = new ConcurrentHashMap<>();

        @Override
        public void updateReadSeq(String userId, String conversationId, long readSeq) {
            store.compute(key(userId, conversationId), (k, existing) -> {
                UserConversationSyncPoint sp = existing == null ? newPoint(userId, conversationId) : existing;
                sp.setReadSeq(Math.max(sp.getReadSeq(), readSeq));
                return sp;
            });
        }

        @Override
        public long getMaxSeq(String userId, String conversationId) {
            UserConversationSyncPoint sp = store.get(key(userId, conversationId));
            return sp == null ? 0L : sp.getMaxSeq();
        }

        @Override
        public void updateMaxSeq(String userId, String conversationId, long maxSeq) {
            store.compute(key(userId, conversationId), (k, existing) -> {
                UserConversationSyncPoint sp = existing == null ? newPoint(userId, conversationId) : existing;
                sp.setMaxSeq(Math.max(sp.getMaxSeq(), maxSeq));
                return sp;
            });
        }

        @Override
        public long getMinSeq(String userId, String conversationId) {
            UserConversationSyncPoint sp = store.get(key(userId, conversationId));
            return sp == null ? 0L : sp.getMinSeq();
        }

        @Override
        public void updateMinSeq(String userId, String conversationId, long minSeq) {
            store.compute(key(userId, conversationId), (k, existing) -> {
                UserConversationSyncPoint sp = existing == null ? newPoint(userId, conversationId) : existing;
                sp.setMinSeq(minSeq);
                return sp;
            });
        }

        @Override
        public long getDeletedSeq(String userId, String conversationId) {
            UserConversationSyncPoint sp = store.get(key(userId, conversationId));
            return sp == null ? 0L : sp.getDeletedSeq();
        }

        @Override
        public void updateDeletedSeq(String userId, String conversationId, long deletedSeq) {
            store.compute(key(userId, conversationId), (k, existing) -> {
                UserConversationSyncPoint sp = existing == null ? newPoint(userId, conversationId) : existing;
                sp.setDeletedSeq(Math.max(sp.getDeletedSeq(), deletedSeq));
                return sp;
            });
        }

        @Override
        public long getReadSeq(String userId, String conversationId) {
            UserConversationSyncPoint sp = store.get(key(userId, conversationId));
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
            return Optional.ofNullable(store.get(key(userId, conversationId))).map(InMemorySyncPointRepository::copy);
        }

        @Override
        public List<UserConversationSyncPoint> findByIds(String userId, List<String> conversationIds) {
            List<UserConversationSyncPoint> out = new ArrayList<>();
            for (String id : conversationIds) {
                UserConversationSyncPoint sp = store.get(key(userId, id));
                if (sp != null) {
                    out.add(copy(sp));
                }
            }
            return out;
        }

        @Override
        public List<UserConversationSyncPoint> findByKeys(Collection<UserConversationRepository.ConversationKey> keys) {
            if (keys == null || keys.isEmpty()) {
                return List.of();
            }
            List<UserConversationSyncPoint> out = new ArrayList<>();
            for (UserConversationRepository.ConversationKey k : keys) {
                if (k == null) {
                    continue;
                }
                UserConversationSyncPoint sp = store.get(key(k.ownerUserId(), k.conversationId()));
                if (sp != null) {
                    out.add(copy(sp));
                }
            }
            return out;
        }

        @Override
        public List<UserConversationSyncPoint> lockByKeys(Collection<UserConversationRepository.ConversationKey> keys) {
            if (keys == null || keys.isEmpty()) {
                return List.of();
            }
            List<UserConversationSyncPoint> out = new ArrayList<>();
            for (UserConversationRepository.ConversationKey k : keys) {
                if (k == null) {
                    continue;
                }
                UserConversationSyncPoint sp = store.computeIfAbsent(
                        key(k.ownerUserId(), k.conversationId()),
                        ignored -> newPoint(k.ownerUserId(), k.conversationId()));
                out.add(copy(sp));
            }
            return out;
        }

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
                    .map(InMemorySyncPointRepository::copy)
                    .toList();
            scanCount.addAndGet(page.size());
            return page;
        }

        @Override
        public synchronized boolean compareAndSetViewRepairCheckpoint(
                String userId, ViewRepairCheckpoint expected, String after, boolean wrapped) {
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
                    .map(InMemorySyncPointRepository::copy)
                    .toList();
        }

        private static UserConversationSyncPoint copy(UserConversationSyncPoint src) {
            UserConversationSyncPoint sp = newPoint(src.getUserId(), src.getConversationId());
            sp.setReadSeq(src.getReadSeq());
            sp.setMaxSeq(src.getMaxSeq());
            sp.setMinSeq(src.getMinSeq());
            sp.setDeletedSeq(src.getDeletedSeq());
            return sp;
        }

        private static UserConversationSyncPoint newPoint(String userId, String convId) {
            UserConversationSyncPoint sp = new UserConversationSyncPoint();
            sp.setId(userId + ":" + convId);
            sp.setUserId(userId);
            sp.setConversationId(convId);
            return sp;
        }

        private static String key(String userId, String convId) {
            return userId + "\0" + convId;
        }
    }

    static final class InMemoryVersionLogRepository implements ConversationVersionLogRepository {

        private final ConcurrentHashMap<String, List<ConversationVersionLog>> logsByOwner = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, AtomicLong> versionByOwner = new ConcurrentHashMap<>();

        @Override
        public ConversationVersionLog append(
                String ownerUserId,
                String conversationId,
                ConversationVersionOperation operation) {
            long version = versionByOwner.computeIfAbsent(ownerUserId, ignored -> new AtomicLong()).incrementAndGet();
            ConversationVersionLog entry = new ConversationVersionLog();
            entry.setId(ownerUserId + ":v:" + version);
            entry.setOwnerUserId(ownerUserId);
            entry.setVersionId("v");
            entry.setVersion(version);
            entry.setConversationId(conversationId);
            entry.setOperation(operation);
            entry.setCreatedAt(System.currentTimeMillis());
            logsByOwner.computeIfAbsent(ownerUserId, ignored -> new ArrayList<>());
            synchronized (logsByOwner.get(ownerUserId)) {
                logsByOwner.get(ownerUserId).add(entry);
            }
            return entry;
        }

        @Override
        public void appendBatch(List<VersionLogEntry> entries) {
            if (entries == null || entries.isEmpty()) {
                return;
            }
            for (VersionLogEntry entry : entries) {
                if (entry != null) {
                    append(entry.ownerUserId(), entry.conversationId(), entry.operation());
                }
            }
        }

        @Override
        public Optional<ConversationVersionLog> findLatest(String ownerUserId) {
            List<ConversationVersionLog> list = logsByOwner.get(ownerUserId);
            if (list == null || list.isEmpty()) {
                return Optional.empty();
            }
            synchronized (list) {
                return Optional.of(list.get(list.size() - 1));
            }
        }

        @Override
        public Optional<ConversationVersionLog> findEarliest(String ownerUserId, String versionId) {
            List<ConversationVersionLog> list = logsByOwner.get(ownerUserId);
            if (list == null || list.isEmpty()) {
                return Optional.empty();
            }
            synchronized (list) {
                return Optional.of(list.get(0));
            }
        }

        @Override
        public List<ConversationVersionLog> findAfter(String ownerUserId, String versionId, long version, int limit) {
            List<ConversationVersionLog> list = logsByOwner.get(ownerUserId);
            if (list == null) {
                return List.of();
            }
            synchronized (list) {
                return list.stream().filter(l -> l.getVersion() > version).limit(limit).toList();
            }
        }

        int countLogs(String ownerUserId, String conversationId, ConversationVersionOperation op) {
            List<ConversationVersionLog> list = logsByOwner.getOrDefault(ownerUserId, List.of());
            synchronized (list) {
                return (int) list.stream()
                        .filter(l -> conversationId.equals(l.getConversationId()) && l.getOperation() == op)
                        .count();
            }
        }
    }
}
