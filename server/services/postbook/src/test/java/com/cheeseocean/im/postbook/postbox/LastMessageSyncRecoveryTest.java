package com.cheeseocean.im.postbook.postbox;

import com.cheeseocean.im.common.api.business.domain.ConversationVersionLog;
import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.GroupMember;
import com.cheeseocean.im.common.api.business.domain.GroupMemberEpoch;
import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.dto.conversation.ConversationIncrementalSyncResult;
import com.cheeseocean.im.common.api.dto.conversation.MemberVersionRange;
import com.cheeseocean.im.common.api.dto.conversation.PullMessages;
import com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SeqRangePage;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.common.api.enums.GroupStatusEnum;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.core.business.repository.ConversationDeliveryPreferenceRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 末条消息同步恢复专项回归：覆盖用户水位异步写回前进程中断叠加保留/清空 Redis 时，
 * 已删会话视图自愈、正常全量水位发现、按区间补拉及普通群成员 epoch 隔离约束。
 */
class LastMessageSyncRecoveryTest {

    @Test
    void deletedSingleChatLastMessageShouldRecoverWhenRedisPreservedOrFlushed() {
        for (boolean flushRedis : List.of(false, true)) {
            Harness h = new Harness();
            String convId = "s:u1:u2";
            h.seedView("u2", convId, ChatType.PRIVATE.getCode(), "u1");
            h.syncPoints.updateMaxSeq("u2", convId, 10L);
            h.syncPoints.updateDeletedSeq("u2", convId, 10L);
            if (!flushRedis) {
                h.publishedMax.put(convId, 11L);
            }
            h.persistedMessages.computeIfAbsent(convId, ignored -> new ArrayList<>())
                    .add(message(convId, 11L, "srv-11", "u1", "u2", 0L));

            ConversationIncrementalSyncResult sync = h.conversationService.syncConversations("u2", "", 0L, 0L);
            assertNotNull(h.conversationService.getConversation("u2", convId), "flushRedis=" + flushRedis);
            assertTrue(sync.getInsert().stream().anyMatch(c -> convId.equals(c.getConversationId())),
                    "flushRedis=" + flushRedis);

            Map<String, Long> maxSeqs = h.syncService.getConversationMaxSeqs("u2", List.of());
            assertEquals(11L, maxSeqs.get(convId), "flushRedis=" + flushRedis);

            SeqRangeRequest req = new SeqRangeRequest();
            req.setConversationId(convId);
            req.setBeginSeq(11L);
            req.setEndSeq(11L);
            PullMessages pulled = h.syncService.pullMessagesBySeqRanges("u2", List.of(req), 20);
            assertEquals(List.of("srv-11"),
                    pulled.getMessagesByConversation().get(convId).stream().map(Message::getServerMsgId).toList(),
                    "flushRedis=" + flushRedis);
            assertEquals(Boolean.TRUE, pulled.getCompletedByConversation().get(convId));

            // 恢复后再次删除且无新消息，即使再次清空 Redis 也不得复活已删会话
            h.conversationService.deleteConversation("u2", convId);
            h.publishedMax.clear();
            ConversationIncrementalSyncResult afterDelete = h.conversationService.syncConversations("u2", "", 0L, 0L);
            assertNull(h.conversationService.getConversation("u2", convId), "flushRedis=" + flushRedis);
            assertTrue(afterDelete.getInsert().stream().noneMatch(c -> convId.equals(c.getConversationId())));
        }
    }

    @Test
    void deletedSingleChatWithoutNewerMessageMustNotResurrectAfterRedisFlush() {
        Harness h = new Harness();
        String convId = "s:u1:u2";
        h.seedView("u2", convId, ChatType.PRIVATE.getCode(), "u1");
        h.syncPoints.updateMaxSeq("u2", convId, 10L);
        h.syncPoints.updateDeletedSeq("u2", convId, 10L);
        h.persistedMessages.computeIfAbsent(convId, ignored -> new ArrayList<>())
                .add(message(convId, 10L, "srv-10", "u1", "u2", 0L));

        ConversationIncrementalSyncResult sync = h.conversationService.syncConversations("u2", "", 0L, 0L);
        assertNull(h.conversationService.getConversation("u2", convId));
        assertTrue(sync.getInsert().isEmpty());
        assertTrue(h.syncService.getConversationMaxSeqs("u2", List.of()).isEmpty());
    }

    @Test
    void deletedNormalGroupColdRecoveryMustEnforceMemberEpochRanges() {
        Harness h = new Harness();
        String groupId = "grp-1";
        String convId = "g:" + groupId;
        Group group = new Group();
        group.setGroupId(groupId);
        group.setGroupType(GroupTypeEnum.NORMAL_GROUP);
        group.setStatus(GroupStatusEnum.NORMAL);
        group.setMembershipVersion(3L);
        h.groups.put(groupId, group);
        h.groupMembers.computeIfAbsent(groupId, ignored -> new LinkedHashSet<>()).add("u2");
        // u2 在版本 [1, 2) 在群，版本 2 离群，版本 [3, MAX) 重新入群
        h.epochs.add(epoch(groupId, "u2", 1L, 2L));
        h.epochs.add(epoch(groupId, "u2", 3L, Long.MAX_VALUE));

        h.seedView("u2", convId, ChatType.GROUP.getCode(), groupId);
        h.syncPoints.updateMaxSeq("u2", convId, 10L);
        h.syncPoints.updateDeletedSeq("u2", convId, 10L);
        // 版本 2（u2 离群期间）的 seq=11 不可见，不得复活已删除的会话视图
        h.persistedMessages.computeIfAbsent(convId, ignored -> new ArrayList<>())
                .add(message(convId, 10L, "srv-10", "u1", "", 1L));
        h.persistedMessages.get(convId).add(message(convId, 11L, "srv-11", "u1", "", 2L));

        h.conversationService.syncConversations("u2", "", 0L, 0L);
        assertNull(h.conversationService.getConversation("u2", convId), "离群版本区间消息不得复活会话视图");

        // 版本 3（u2 重入后）提交末条 seq=12，且异步水位未落库 + Redis 清空 -> 应自动重现并可拉取 seq=12
        h.persistedMessages.get(convId).add(message(convId, 12L, "srv-12", "u1", "", 3L));
        h.conversationService.syncConversations("u2", "", 0L, 0L);
        assertNotNull(h.conversationService.getConversation("u2", convId));
        assertEquals(12L, h.syncService.getConversationMaxSeqs("u2", List.of()).get(convId));

        SeqRangeRequest req = new SeqRangeRequest();
        req.setConversationId(convId);
        req.setBeginSeq(11L);
        req.setEndSeq(12L);
        PullMessages pulled = h.syncService.pullMessagesBySeqRanges("u2", List.of(req), 20);
        assertEquals(List.of("srv-12"),
                pulled.getMessagesByConversation().get(convId).stream().map(Message::getServerMsgId).toList());
    }

    @Test
    void coldHistoryFailureDuringDeletedViewSyncMustFailClosedAndRecover() {
        Harness h = new Harness();
        String convId = "s:u1:u2";
        h.seedView("u2", convId, ChatType.PRIVATE.getCode(), "u1");
        h.syncPoints.updateDeletedSeq("u2", convId, 10L);
        h.persistedMessages.computeIfAbsent(convId, ignored -> new ArrayList<>())
                .add(message(convId, 11L, "srv-11", "u1", "u2", 0L));
        h.failNextHistoryLookup = true;

        assertThrows(IllegalStateException.class,
                () -> h.conversationService.syncConversations("u2", "", 0L, 0L));

        h.failNextHistoryLookup = false;
        ConversationIncrementalSyncResult sync = h.conversationService.syncConversations("u2", "", 0L, 0L);
        assertNotNull(h.conversationService.getConversation("u2", convId));
        assertTrue(sync.getInsert().stream().anyMatch(c -> convId.equals(c.getConversationId())));
    }

    @Test
    void coldDeletedEmptyHistoryShouldAdvanceCheckpointWithoutResurrection() {
        Harness h = new Harness();
        String convId = "s:u1:u2";
        h.syncPoints.updateDeletedSeq("u2", convId, 10L);
        // 持久历史为空（0L），与历史服务不可用（抛异常）不同：应不复活会话并正常完成检查点推进。
        h.conversationService.syncConversations("u2", "", 0L, 0L);
        assertNull(h.convRepo.findOne("u2", convId));
        assertTrue(h.syncService.getConversationMaxSeqs("u2", List.of()).isEmpty());
    }

    private static GroupMemberEpoch epoch(String groupId, String userId, long joined, long leftExclusive) {
        GroupMemberEpoch epoch = new GroupMemberEpoch();
        epoch.setGroupId(groupId);
        epoch.setUserId(userId);
        epoch.setJoinedVersion(joined);
        epoch.setLeftVersionExclusive(leftExclusive);
        return epoch;
    }

    private static Message message(
            String convId,
            long seq,
            String serverMsgId,
            String senderId,
            String receiverId,
            long membershipVersion) {
        Message msg = new Message();
        msg.setConversationId(convId);
        msg.setSeq(seq);
        msg.setServerMsgId(serverMsgId);
        msg.setSenderId(senderId);
        msg.setReceiverId(receiverId);
        msg.setChatType(convId.startsWith("g:") ? ChatType.GROUP : ChatType.PRIVATE);
        msg.setMembershipVersion(membershipVersion);
        return msg;
    }

    private static final class Harness {
        final Map<String, Long> publishedMax = new ConcurrentHashMap<>();
        final Map<String, List<Message>> persistedMessages = new ConcurrentHashMap<>();
        final Map<String, Group> groups = new ConcurrentHashMap<>();
        final Map<String, Set<String>> groupMembers = new ConcurrentHashMap<>();
        final List<GroupMemberEpoch> epochs = new ArrayList<>();
        volatile boolean failNextHistoryLookup;

        final InMemoryConvRepo convRepo = new InMemoryConvRepo();
        final InMemoryVersionLogRepo versionLogs = new InMemoryVersionLogRepo();
        final InMemorySyncPointRepo syncPoints = new InMemorySyncPointRepo();
        final ConversationServiceImpl conversationService;
        final ConversationSyncServiceImpl syncService;

        @SuppressWarnings({"rawtypes", "unchecked"})
        Harness() {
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

            GroupRepository groupRepo = mock(GroupRepository.class);
            when(groupRepo.findById(anyString())).thenAnswer(inv -> Optional.ofNullable(groups.get(inv.getArgument(0))));
            when(groupRepo.findByIds(any())).thenAnswer(inv -> {
                Collection<String> ids = inv.getArgument(0);
                List<Group> found = new ArrayList<>();
                for (String id : ids) {
                    Group g = groups.get(id);
                    if (g != null) {
                        found.add(g);
                    }
                }
                return found;
            });

            GroupMemberRepository memberRepo = mock(GroupMemberRepository.class);
            when(memberRepo.existsByGroupAndUser(anyString(), anyString())).thenAnswer(inv -> {
                Set<String> members = groupMembers.get(inv.getArgument(0));
                return members != null && members.contains(inv.getArgument(1));
            });
            when(memberRepo.findInGroups(anyString(), any())).thenAnswer(inv -> {
                String uid = inv.getArgument(0);
                Collection<String> gids = inv.getArgument(1);
                List<GroupMember> list = new ArrayList<>();
                for (String gid : gids) {
                    Set<String> members = groupMembers.get(gid);
                    if (members != null && members.contains(uid)) {
                        GroupMember m = new GroupMember();
                        m.setGroupId(gid);
                        m.setUserId(uid);
                        list.add(m);
                    }
                }
                return list;
            });
            when(memberRepo.findGroupIdsByUserId(anyString())).thenAnswer(inv -> {
                String uid = inv.getArgument(0);
                List<String> gids = new ArrayList<>();
                groupMembers.forEach((gid, members) -> {
                    if (members.contains(uid)) {
                        gids.add(gid);
                    }
                });
                return gids;
            });

            GroupMemberEpochRepository epochRepo = mock(GroupMemberEpochRepository.class);
            when(epochRepo.findForUser(anyString(), any())).thenAnswer(inv -> {
                String uid = inv.getArgument(0);
                Collection<String> gids = inv.getArgument(1);
                return epochs.stream()
                        .filter(e -> uid.equals(e.getUserId()) && gids.contains(e.getGroupId()))
                        .toList();
            });

            ConversationStateStore stateStore = mock(ConversationStateStore.class);
            when(stateStore.getConversationPublished(anyString())).thenAnswer(inv -> {
                String convId = inv.getArgument(0);
                Long v = publishedMax.get(convId);
                return v != null ? new ConversationStateStore.PublishedProgress(v, 0L) : null;
            });
            when(stateStore.getConversationPublishedBatch(any())).thenAnswer(inv -> {
                Collection<String> convIds = inv.getArgument(0);
                Map<String, ConversationStateStore.PublishedProgress> map = new LinkedHashMap<>();
                for (String convId : convIds) {
                    Long v = publishedMax.get(convId);
                    if (v != null) {
                        map.put(convId, new ConversationStateStore.PublishedProgress(v, 0L));
                    }
                }
                return map;
            });

            MessageHistoryQueryService historyQuery = mock(MessageHistoryQueryService.class);
            when(historyQuery.findMaxPersistedSeq(anyString(), any())).thenAnswer(inv -> {
                if (failNextHistoryLookup) {
                    throw new IllegalStateException("history unavailable");
                }
                String convId = inv.getArgument(0);
                List<MemberVersionRange> ranges = inv.getArgument(1);
                return computeVisibleMaxSeq(convId, ranges);
            });
            when(historyQuery.findMaxPersistedSeqBatch(any())).thenAnswer(inv -> {
                if (failNextHistoryLookup) {
                    throw new IllegalStateException("history unavailable");
                }
                List<SeqRangeRequest> reqs = inv.getArgument(0);
                Map<String, Long> map = new LinkedHashMap<>();
                for (SeqRangeRequest r : reqs) {
                    long max = computeVisibleMaxSeq(r.getConversationId(), r.getVisibleVersionRanges());
                    if (max > 0L) {
                        map.put(r.getConversationId(), max);
                    }
                }
                return map;
            });
            when(historyQuery.pullMessagesPageBySeqRange(anyString(), any(Long.class), any(Long.class), anyInt()))
                    .thenAnswer(inv -> pullPage(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2), null));
            when(historyQuery.pullMessagesPageBySeqRange(
                    anyString(), any(Long.class), any(Long.class), anyInt(), any()))
                    .thenAnswer(inv -> pullPage(
                            inv.getArgument(0), inv.getArgument(1), inv.getArgument(2), inv.getArgument(4)));

            ConversationPermissionServiceImpl permissionService =
                    ConversationPermissionServiceTestFactory.create(memberRepo);
            ConversationDeliveryPreferenceRepository deliveryPrefRepo =
                    mock(ConversationDeliveryPreferenceRepository.class);
            PersistenceTransactionExecutor txExecutor = Runnable::run;
            PostCommitCacheInvalidator invalidator = new PostCommitCacheInvalidator();
            ConversationVisibilityResolver visibilityResolver =
                    new ConversationVisibilityResolver(stateStore, syncPoints, groupRepo, memberRepo, epochRepo);
            ConversationViewCache viewCache = new ConversationViewCache(
                    convRepo, deliveryPrefRepo, cacheStore, permissionService, invalidator,
                    syncPoints, visibilityResolver, historyQuery);
            ConversationSettingsMutationService mutationService = new ConversationSettingsMutationService(
                    convRepo,
                    versionLogs,
                    deliveryPrefRepo,
                    syncPoints,
                    groupRepo,
                    epochRepo,
                    stateStore,
                    permissionService,
                    txExecutor,
                    viewCache,
                    historyQuery);
            this.conversationService = new ConversationServiceImpl(
                    viewCache, mutationService, convRepo, versionLogs, permissionService);
            this.syncService = new ConversationSyncServiceImpl(
                    conversationService,
                    syncPoints,
                    groupRepo,
                    memberRepo,
                    epochRepo,
                    stateStore,
                    historyQuery,
                    mock(ReadStateService.class));
        }

        private void seedView(String ownerUserId, String convId, int chatType, String targetId) {
            UserConversation uc = new UserConversation();
            uc.setOwnerUserId(ownerUserId);
            uc.setConversationId(convId);
            uc.setChatType(chatType);
            uc.setTargetId(targetId);
            convRepo.createIfAbsent(uc);
        }

        private long computeVisibleMaxSeq(String convId, List<MemberVersionRange> ranges) {
            return persistedMessages.getOrDefault(convId, List.of()).stream()
                    .filter(m -> ranges == null || MemberVersionRange.anyContains(ranges, m.getMembershipVersion()))
                    .mapToLong(Message::getSeq)
                    .max()
                    .orElse(0L);
        }

        private SeqRangePage pullPage(String convId, long begin, long end, List<MemberVersionRange> ranges) {
            List<Message> matched = persistedMessages.getOrDefault(convId, List.of()).stream()
                    .filter(m -> m.getSeq() >= begin && m.getSeq() <= end)
                    .filter(m -> ranges == null || MemberVersionRange.anyContains(ranges, m.getMembershipVersion()))
                    .sorted(Comparator.comparingLong(Message::getSeq))
                    .toList();
            SeqRangePage page = new SeqRangePage();
            page.setMessages(new ArrayList<>(matched));
            page.setCoveredEndSeq(end);
            page.setNextBeginSeq(end + 1L);
            page.setCompleted(true);
            return page;
        }
    }

    private static final class InMemoryConvRepo implements UserConversationRepository {
        final Map<ConversationKey, UserConversation> store = new ConcurrentHashMap<>();

        @Override
        public boolean createIfAbsent(UserConversation conversation) {
            return store.putIfAbsent(
                    new ConversationKey(conversation.getOwnerUserId(), conversation.getConversationId()),
                    conversation) == null;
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
        public Set<ConversationKey> findExistingKeys(Collection<ConversationKey> keys) {
            Set<ConversationKey> existing = new LinkedHashSet<>();
            for (ConversationKey key : keys) {
                if (store.containsKey(key)) {
                    existing.add(key);
                }
            }
            return existing;
        }

        @Override
        public void saveAll(List<UserConversation> conversations) {
            conversations.forEach(c -> store.put(new ConversationKey(c.getOwnerUserId(), c.getConversationId()), c));
        }

        @Override
        public void updateFields(String ownerUserId, String conversationId, Map<String, Object> fields) {
        }

        @Override
        public void updateBatchFields(List<String> ownerUserIds, String conversationId, Map<String, Object> fields) {
        }

        @Override
        public void delete(String ownerUserId, String conversationId) {
            store.remove(new ConversationKey(ownerUserId, conversationId));
        }

        @Override
        public UserConversation findOne(String ownerUserId, String conversationId) {
            return store.get(new ConversationKey(ownerUserId, conversationId));
        }

        @Override
        public List<UserConversation> findAll(String ownerUserId) {
            return store.values().stream()
                    .filter(c -> ownerUserId.equals(c.getOwnerUserId()))
                    .toList();
        }

        @Override
        public List<UserConversation> findByIds(String ownerUserId, List<String> conversationIds) {
            List<UserConversation> list = new ArrayList<>();
            for (String cid : conversationIds) {
                UserConversation c = store.get(new ConversationKey(ownerUserId, cid));
                if (c != null) {
                    list.add(c);
                }
            }
            return list;
        }

        @Override
        public List<String> findConversationIds(String ownerUserId) {
            return findAll(ownerUserId).stream().map(UserConversation::getConversationId).toList();
        }

        @Override
        public List<String> findExistingOwnerUserIds(List<String> ownerUserIds, String conversationId) {
            return ownerUserIds.stream()
                    .filter(uid -> store.containsKey(new ConversationKey(uid, conversationId)))
                    .toList();
        }

        @Override
        public List<String> findNotNotifyConversationIds(String ownerUserId) {
            return List.of();
        }

        @Override
        public List<String> findPinnedConversationIds(String ownerUserId) {
            return List.of();
        }
    }

    private static final class InMemoryVersionLogRepo implements ConversationVersionLogRepository {
        final Map<String, List<ConversationVersionLog>> byOwner = new ConcurrentHashMap<>();
        final AtomicLong seq = new AtomicLong();

        @Override
        public ConversationVersionLog append(
                String ownerUserId, String conversationId, ConversationVersionOperation operation) {
            ConversationVersionLog log = new ConversationVersionLog();
            log.setOwnerUserId(ownerUserId);
            log.setVersionId("v1");
            log.setVersion(seq.incrementAndGet());
            log.setConversationId(conversationId);
            log.setOperation(operation);
            log.setCreatedAt(System.currentTimeMillis());
            byOwner.computeIfAbsent(ownerUserId, ignored -> new ArrayList<>()).add(log);
            return log;
        }

        @Override
        public void appendBatch(List<VersionLogEntry> entries) {
            for (VersionLogEntry e : entries) {
                append(e.ownerUserId(), e.conversationId(), e.operation());
            }
        }

        @Override
        public Optional<ConversationVersionAnchor> findAnchor(String ownerUserId) {
            List<ConversationVersionLog> logs = byOwner.getOrDefault(ownerUserId, List.of());
            if (logs.isEmpty()) {
                return Optional.empty();
            }
            ConversationVersionLog last = logs.get(logs.size() - 1);
            return Optional.of(new ConversationVersionAnchor(
                    ownerUserId, last.getVersionId(), last.getVersion(), last.getCreatedAt()));
        }

        @Override
        public Optional<ConversationVersionLog> findLatest(String ownerUserId) {
            List<ConversationVersionLog> logs = byOwner.getOrDefault(ownerUserId, List.of());
            return logs.isEmpty() ? Optional.empty() : Optional.of(logs.get(logs.size() - 1));
        }

        @Override
        public Optional<ConversationVersionLog> findEarliest(String ownerUserId, String versionId) {
            List<ConversationVersionLog> logs = byOwner.getOrDefault(ownerUserId, List.of());
            return logs.isEmpty() ? Optional.empty() : Optional.of(logs.get(0));
        }

        @Override
        public List<ConversationVersionLog> findAfter(String ownerUserId, String versionId, long afterVersion, int limit) {
            return byOwner.getOrDefault(ownerUserId, List.of()).stream()
                    .filter(l -> l.getVersion() > afterVersion)
                    .limit(limit)
                    .toList();
        }
    }

    private static final class InMemorySyncPointRepo implements UserConversationSyncPointRepository {
        final Map<UserConversationRepository.ConversationKey, UserConversationSyncPoint> store = new HashMap<>();

        private UserConversationSyncPoint getOrCreate(String userId, String convId) {
            return store.computeIfAbsent(new UserConversationRepository.ConversationKey(userId, convId), key -> {
                UserConversationSyncPoint sp = new UserConversationSyncPoint();
                sp.setUserId(userId);
                sp.setConversationId(convId);
                return sp;
            });
        }

        @Override
        public void updateReadSeq(String userId, String conversationId, long readSeq) {
            UserConversationSyncPoint sp = getOrCreate(userId, conversationId);
            sp.setReadSeq(Math.max(sp.getReadSeq(), readSeq));
        }

        @Override
        public long getDeliveredSeq(String userId, String conversationId) {
            UserConversationSyncPoint sp = store.get(new UserConversationRepository.ConversationKey(userId, conversationId));
            return sp == null ? 0L : sp.getDeliveredSeq();
        }

        @Override
        public void updateDeliveredSeqBatch(List<DeliveredSeqUpdate> updates) {
            if (updates == null) {
                return;
            }
            for (DeliveredSeqUpdate update : updates) {
                if (update != null) {
                    UserConversationSyncPoint sp = getOrCreate(update.userId(), update.conversationId());
                    sp.setDeliveredSeq(Math.max(sp.getDeliveredSeq(), update.deliveredSeq()));
                }
            }
        }

        @Override
        public Map<String, Long> getDeliveredSeqMap(Collection<UserConversationRepository.ConversationKey> keys) {
            if (keys == null || keys.isEmpty()) {
                return Map.of();
            }
            Map<String, Long> out = new LinkedHashMap<>();
            for (UserConversationRepository.ConversationKey key : keys) {
                if (key == null) {
                    continue;
                }
                long seq = getDeliveredSeq(key.ownerUserId(), key.conversationId());
                if (seq > 0L) {
                    out.merge(key.conversationId(), seq, Math::max);
                }
            }
            return out;
        }

        @Override
        public void updateMaxSeq(String userId, String conversationId, long maxSeq) {
            UserConversationSyncPoint sp = getOrCreate(userId, conversationId);
            sp.setMaxSeq(Math.max(sp.getMaxSeq(), maxSeq));
        }

        @Override
        public void updateMinSeq(String userId, String conversationId, long minSeq) {
            UserConversationSyncPoint sp = getOrCreate(userId, conversationId);
            sp.setMinSeq(Math.max(sp.getMinSeq(), minSeq));
        }

        @Override
        public void updateDeletedSeq(String userId, String conversationId, long deletedSeq) {
            UserConversationSyncPoint sp = getOrCreate(userId, conversationId);
            sp.setDeletedSeq(Math.max(sp.getDeletedSeq(), deletedSeq));
        }

        @Override
        public long getReadSeq(String userId, String conversationId) {
            UserConversationSyncPoint sp = store.get(new UserConversationRepository.ConversationKey(userId, conversationId));
            return sp == null ? 0L : sp.getReadSeq();
        }

        @Override
        public long getMaxSeq(String userId, String conversationId) {
            UserConversationSyncPoint sp = store.get(new UserConversationRepository.ConversationKey(userId, conversationId));
            return sp == null ? 0L : sp.getMaxSeq();
        }

        @Override
        public long getMinSeq(String userId, String conversationId) {
            UserConversationSyncPoint sp = store.get(new UserConversationRepository.ConversationKey(userId, conversationId));
            return sp == null ? 0L : sp.getMinSeq();
        }

        @Override
        public long getDeletedSeq(String userId, String conversationId) {
            UserConversationSyncPoint sp = store.get(new UserConversationRepository.ConversationKey(userId, conversationId));
            return sp == null ? -1L : sp.getDeletedSeq();
        }

        @Override
        public Optional<UserConversationSyncPoint> find(String userId, String conversationId) {
            return Optional.ofNullable(store.get(new UserConversationRepository.ConversationKey(userId, conversationId)));
        }

        @Override
        public List<UserConversationSyncPoint> findByIds(String userId, List<String> conversationIds) {
            List<UserConversationSyncPoint> list = new ArrayList<>();
            for (String cid : conversationIds) {
                UserConversationSyncPoint sp = store.get(new UserConversationRepository.ConversationKey(userId, cid));
                if (sp != null) {
                    list.add(sp);
                }
            }
            return list;
        }

        @Override
        public List<UserConversationSyncPoint> findByKeys(Collection<UserConversationRepository.ConversationKey> keys) {
            List<UserConversationSyncPoint> list = new ArrayList<>();
            for (UserConversationRepository.ConversationKey k : keys) {
                UserConversationSyncPoint sp = store.get(k);
                if (sp != null) {
                    list.add(sp);
                }
            }
            return list;
        }

        @Override
        public Map<String, Long> getReadSeqMap(String userId, List<String> conversationIds) {
            Map<String, Long> map = new LinkedHashMap<>();
            for (String cid : conversationIds) {
                map.put(cid, getReadSeq(userId, cid));
            }
            return map;
        }

        @Override
        public List<UserConversationSyncPoint> findByUserId(String userId) {
            return store.values().stream().filter(sp -> userId.equals(sp.getUserId())).toList();
        }
    }
}
