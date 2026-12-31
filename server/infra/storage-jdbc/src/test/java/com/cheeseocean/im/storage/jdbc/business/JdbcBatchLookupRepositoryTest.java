package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.common.core.business.repository.BlacklistRepository.BlockPair;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository.ConversationKey;
import com.cheeseocean.im.storage.jdbc.config.StorageJdbcDataSourceFactory;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImUserConversationRecord;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImUserConversationSyncPointRecord;
import org.jooq.DSLContext;
import org.jooq.Record2;
import org.jooq.Result;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.jooq.tools.jdbc.MockConnection;
import org.jooq.tools.jdbc.MockDataProvider;
import org.jooq.tools.jdbc.MockExecuteContext;
import org.jooq.tools.jdbc.MockResult;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_BLACKLIST;
import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_USER;
import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_USER_CONVERSATION;
import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_USER_CONVERSATION_SYNC_POINT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 覆盖 {@link JdbcBlacklistRepository#findBlockedPairs}、
 * {@link JdbcUserRepository#getGlobalReceiveOptionsBatch}、
 * {@link JdbcUserConversationRepository#findByKeys} 与
 * {@link JdbcUserConversationSyncPointRepository#findByKeys} 的分片查询与列映射语义。
 *
 * @author xxxcrel
 */
class JdbcBatchLookupRepositoryTest {

    @Test
    void blacklistFindBlockedPairsShouldMatchDirectionDeduplicateAndChunkBy200() {
        InMemoryBatchLookupProvider provider = new InMemoryBatchLookupProvider();
        // owner=u2 拉黑了 block=u1 => BlockPair(userId=u1, targetUserId=u2) 命中，反向不命中
        provider.blockedOwnerToBlock.add(new TupleKey("u2", "u1"));
        provider.blockedOwnerToBlock.add(new TupleKey("u4", "u3"));
        JdbcBlacklistRepository repo = new JdbcBlacklistRepository(dsl(provider));

        assertTrue(repo.findBlockedPairs(null).isEmpty());
        assertTrue(repo.findBlockedPairs(List.of()).isEmpty());
        assertTrue(repo.findBlockedPairs(Arrays.asList(null, new BlockPair(" ", "u2"), new BlockPair("u1", ""))).isEmpty());
        assertEquals(0, provider.queryChunkSizes.size());

        Set<BlockPair> found = repo.findBlockedPairs(Arrays.asList(
                new BlockPair("u1", "u2"),
                new BlockPair("u1", "u2"),
                new BlockPair("u2", "u1"),
                new BlockPair("u3", "u4"),
                new BlockPair("u5", "u6"),
                null));
        assertEquals(Set.of(new BlockPair("u1", "u2"), new BlockPair("u3", "u4")), found);
        assertEquals(List.of(4), provider.queryChunkSizes);

        provider.queryChunkSizes.clear();
        List<BlockPair> largePairs = new ArrayList<>(450);
        for (int i = 0; i < 450; i++) {
            String sender = "s" + i;
            String receiver = "r" + i;
            largePairs.add(new BlockPair(sender, receiver));
            if (i % 150 == 0) {
                provider.blockedOwnerToBlock.add(new TupleKey(receiver, sender));
            }
        }
        Set<BlockPair> chunkedFound = repo.findBlockedPairs(largePairs);
        assertEquals(Set.of(
                new BlockPair("s0", "r0"),
                new BlockPair("s150", "r150"),
                new BlockPair("s300", "r300")), chunkedFound);
        assertEquals(List.of(200, 200, 50), provider.queryChunkSizes);
    }

    @Test
    void userGetGlobalReceiveOptionsBatchShouldReturnExistingUsersAndChunkBy500() {
        InMemoryBatchLookupProvider provider = new InMemoryBatchLookupProvider();
        provider.userReceiveOpts.put("u1", 2);
        provider.userReceiveOpts.put("u2", 1);
        provider.userReceiveOpts.put("u_null_opt", null);
        JdbcUserRepository repo = new JdbcUserRepository(dsl(provider));

        assertTrue(repo.getGlobalReceiveOptionsBatch(null).isEmpty());
        assertTrue(repo.getGlobalReceiveOptionsBatch(List.of()).isEmpty());
        assertTrue(repo.getGlobalReceiveOptionsBatch(Arrays.asList(null, "  ")).isEmpty());
        assertEquals(0, provider.queryChunkSizes.size());

        Map<String, Integer> opts = repo.getGlobalReceiveOptionsBatch(
                Arrays.asList("u1", "u2", "u1", "u_missing", "u_null_opt", "", null));
        assertEquals(Map.of("u1", 2, "u2", 1, "u_null_opt", 0), opts);
        assertFalse(opts.containsKey("u_missing"));
        assertEquals(List.of(4), provider.queryChunkSizes);

        provider.queryChunkSizes.clear();
        List<String> manyIds = new ArrayList<>(1_050);
        for (int i = 0; i < 1_050; i++) {
            String userId = "user_" + i;
            manyIds.add(userId);
            if (i == 0 || i == 500 || i == 1_049) {
                provider.userReceiveOpts.put(userId, 2);
            }
        }
        Map<String, Integer> chunkedOpts = repo.getGlobalReceiveOptionsBatch(manyIds);
        assertEquals(Map.of("user_0", 2, "user_500", 2, "user_1049", 2), chunkedOpts);
        assertEquals(List.of(500, 500, 50), provider.queryChunkSizes);
    }

    @Test
    void userConversationFindByKeysShouldMapFieldsIdenticallyAndChunkBy200() {
        InMemoryBatchLookupProvider provider = new InMemoryBatchLookupProvider();
        StoredConversation c1 = new StoredConversation(
                "u1", "s:u1:u2", 1, "u2", 2, 5, true, "{\"k\":1}", 1, true, 86_400L, 100L, 200L, 300L);
        StoredConversation c2 = new StoredConversation(
                "u2", "s:u1:u2", 1, "u1", 1, 0, false, null, 0, false, 0L, 0L, 210L, 310L);
        provider.conversations.put(new TupleKey("u1", "s:u1:u2"), c1);
        provider.conversations.put(new TupleKey("u2", "s:u1:u2"), c2);
        JdbcUserConversationRepository repo = new JdbcUserConversationRepository(dsl(provider));

        assertTrue(repo.findByKeys(null).isEmpty());
        assertTrue(repo.findByKeys(List.of()).isEmpty());
        assertTrue(repo.findByKeys(Arrays.asList(null, new ConversationKey(" ", "s:u1:u2"))).isEmpty());
        assertEquals(0, provider.queryChunkSizes.size());

        List<UserConversation> found = repo.findByKeys(Arrays.asList(
                new ConversationKey("u1", "s:u1:u2"),
                new ConversationKey("u1", "s:u1:u2"),
                new ConversationKey("u2", "s:u1:u2"),
                new ConversationKey("u3", "s:u1:u3"),
                null));
        assertEquals(2, found.size());
        UserConversation first = found.stream()
                .filter(c -> "u1".equals(c.getOwnerUserId()))
                .findFirst()
                .orElseThrow();
        assertEquals("s:u1:u2", first.getConversationId());
        assertEquals(1, first.getChatType());
        assertEquals("u2", first.getTargetId());
        assertEquals(2, first.getReceiveOpt());
        assertEquals(5, first.getUnreadCount());
        assertTrue(first.isPinned());
        assertEquals("{\"k\":1}", first.getAttachedInfo());
        assertEquals(1, first.getGroupAtType());
        assertTrue(first.isAutoCleanup());
        assertEquals(86_400L, first.getCleanupCycle());
        assertEquals(100L, first.getLatestCleanupTime());
        assertEquals(200L, first.getCreatedAt());
        assertEquals(300L, first.getUpdatedAt());
        assertEquals(List.of(3), provider.queryChunkSizes);

        provider.queryChunkSizes.clear();
        List<ConversationKey> manyKeys = new ArrayList<>(450);
        for (int i = 0; i < 450; i++) {
            String owner = "u" + i;
            String cid = "s:a:" + i;
            manyKeys.add(new ConversationKey(owner, cid));
            if (i == 0 || i == 250 || i == 449) {
                provider.conversations.put(new TupleKey(owner, cid), new StoredConversation(
                        owner, cid, 1, "a", 2, 0, false, null, 0, false, 0L, 0L, 1L, 2L));
            }
        }
        List<UserConversation> chunkedFound = repo.findByKeys(manyKeys);
        assertEquals(3, chunkedFound.size());
        assertEquals(List.of(200, 200, 50), provider.queryChunkSizes);
    }

    @Test
    void userConversationSyncPointFindByKeysShouldMapFieldsIdenticallyAndChunkBy200() {
        InMemoryBatchLookupProvider provider = new InMemoryBatchLookupProvider();
        provider.syncPoints.put(new TupleKey("u1", "s:u1:u2"), new StoredSyncPoint("u1", "s:u1:u2", 10L, 15L, 2L, 4L, 12L));
        provider.syncPoints.put(new TupleKey("u2", "s:u1:u2"), new StoredSyncPoint("u2", "s:u1:u2", 5L, 15L, 0L, null, 15L));
        JdbcUserConversationSyncPointRepository repo = new JdbcUserConversationSyncPointRepository(
                dsl(provider), new TransactionTemplate(new NoOpTransactionManager()));

        assertTrue(repo.findByKeys(null).isEmpty());
        assertTrue(repo.findByKeys(List.of()).isEmpty());
        assertTrue(repo.findByKeys(Arrays.asList(null, new ConversationKey("u1", " "))).isEmpty());
        assertEquals(0, provider.queryChunkSizes.size());

        List<UserConversationSyncPoint> found = repo.findByKeys(Arrays.asList(
                new ConversationKey("u1", "s:u1:u2"),
                new ConversationKey("u1", "s:u1:u2"),
                new ConversationKey("u2", "s:u1:u2"),
                new ConversationKey("u3", "s:u1:u3"),
                null));
        assertEquals(2, found.size());
        UserConversationSyncPoint p1 = found.stream()
                .filter(p -> "u1".equals(p.getUserId()))
                .findFirst()
                .orElseThrow();
        assertEquals("u1:s:u1:u2", p1.getId());
        assertEquals(10L, p1.getReadSeq());
        assertEquals(15L, p1.getMaxSeq());
        assertEquals(2L, p1.getMinSeq());
        assertEquals(4L, p1.getDeletedSeq());
        assertEquals(12L, p1.getDeliveredSeq());

        UserConversationSyncPoint p2 = found.stream()
                .filter(p -> "u2".equals(p.getUserId()))
                .findFirst()
                .orElseThrow();
        assertEquals(-1L, p2.getDeletedSeq());
        assertEquals(15L, p2.getDeliveredSeq());
        assertEquals(List.of(3), provider.queryChunkSizes);

        provider.queryChunkSizes.clear();
        List<ConversationKey> manyKeys = new ArrayList<>(450);
        for (int i = 0; i < 450; i++) {
            String owner = "u" + i;
            String cid = "s:b:" + i;
            manyKeys.add(new ConversationKey(owner, cid));
            if (i == 10 || i == 210 || i == 410) {
                provider.syncPoints.put(new TupleKey(owner, cid), new StoredSyncPoint(owner, cid, 1L, 2L, 0L, -1L, 2L));
            }
        }
        List<UserConversationSyncPoint> chunkedFound = repo.findByKeys(manyKeys);
        assertEquals(3, chunkedFound.size());
        assertEquals(List.of(200, 200, 50), provider.queryChunkSizes);
    }

    private static DSLContext dsl(InMemoryBatchLookupProvider provider) {
        return DSL.using(
                new MockConnection(provider),
                SQLDialect.POSTGRES,
                StorageJdbcDataSourceFactory.createJooqSettings(10));
    }

    private record TupleKey(String first, String second) {
    }

    private record StoredConversation(
            String ownerUserId,
            String conversationId,
            int chatType,
            String targetId,
            int receiveOpt,
            int unreadCount,
            boolean pinned,
            String attachedInfo,
            int groupAtType,
            boolean autoCleanup,
            long cleanupCycle,
            long latestCleanupTime,
            long createdAt,
            long updatedAt) {
    }

    private record StoredSyncPoint(
            String userId,
            String conversationId,
            long readSeq,
            long maxSeq,
            long minSeq,
            Long deletedSeq,
            long deliveredSeq) {
    }

    private static final class InMemoryBatchLookupProvider implements MockDataProvider {

        private final DSLContext factory = DSL.using(SQLDialect.POSTGRES);
        private final Set<TupleKey> blockedOwnerToBlock = new LinkedHashSet<>();
        private final Map<String, Integer> userReceiveOpts = new LinkedHashMap<>();
        private final Map<TupleKey, StoredConversation> conversations = new LinkedHashMap<>();
        private final Map<TupleKey, StoredSyncPoint> syncPoints = new LinkedHashMap<>();
        private final List<Integer> queryChunkSizes = new ArrayList<>();

        @Override
        public MockResult[] execute(MockExecuteContext ctx) throws SQLException {
            String sql = ctx.sql().toLowerCase(Locale.ROOT);
            Object[] bindings = ctx.bindings();
            if (sql.contains("from im_blacklist")) {
                int pairCount = bindings.length / 2;
                queryChunkSizes.add(pairCount);
                Result<Record2<String, String>> result = factory.newResult(
                        IM_BLACKLIST.OWNER_USER_ID, IM_BLACKLIST.BLOCK_USER_ID);
                for (int i = 0; i < pairCount; i++) {
                    String owner = (String) bindings[i * 2];
                    String block = (String) bindings[i * 2 + 1];
                    if (blockedOwnerToBlock.contains(new TupleKey(owner, block))) {
                        Record2<String, String> rec = factory.newRecord(
                                IM_BLACKLIST.OWNER_USER_ID, IM_BLACKLIST.BLOCK_USER_ID);
                        rec.set(IM_BLACKLIST.OWNER_USER_ID, owner);
                        rec.set(IM_BLACKLIST.BLOCK_USER_ID, block);
                        result.add(rec);
                    }
                }
                return new MockResult[] { new MockResult(result.size(), result) };
            }
            if (sql.contains("from im_user ") || sql.endsWith("from im_user")) {
                queryChunkSizes.add(bindings.length);
                Result<Record2<String, Integer>> result = factory.newResult(IM_USER.USER_ID, IM_USER.RECEIVE_OPT);
                for (Object binding : bindings) {
                    String userId = (String) binding;
                    if (userReceiveOpts.containsKey(userId)) {
                        Record2<String, Integer> rec = factory.newRecord(IM_USER.USER_ID, IM_USER.RECEIVE_OPT);
                        rec.set(IM_USER.USER_ID, userId);
                        rec.set(IM_USER.RECEIVE_OPT, userReceiveOpts.get(userId));
                        result.add(rec);
                    }
                }
                return new MockResult[] { new MockResult(result.size(), result) };
            }
            if (sql.contains("from im_user_conversation_sync_point")) {
                int keyCount = bindings.length / 2;
                queryChunkSizes.add(keyCount);
                Result<ImUserConversationSyncPointRecord> result = factory.newResult(IM_USER_CONVERSATION_SYNC_POINT);
                for (int i = 0; i < keyCount; i++) {
                    String userId = (String) bindings[i * 2];
                    String conversationId = (String) bindings[i * 2 + 1];
                    StoredSyncPoint stored = syncPoints.get(new TupleKey(userId, conversationId));
                    if (stored != null) {
                        ImUserConversationSyncPointRecord rec = factory.newRecord(IM_USER_CONVERSATION_SYNC_POINT);
                        rec.setUserId(stored.userId());
                        rec.setConversationId(stored.conversationId());
                        rec.setReadSeq(stored.readSeq());
                        rec.setMaxSeq(stored.maxSeq());
                        rec.setMinSeq(stored.minSeq());
                        rec.setDeletedSeq(stored.deletedSeq());
                        rec.setDeliveredSeq(stored.deliveredSeq());
                        result.add(rec);
                    }
                }
                return new MockResult[] { new MockResult(result.size(), result) };
            }
            if (sql.contains("from im_user_conversation")) {
                int keyCount = bindings.length / 2;
                queryChunkSizes.add(keyCount);
                Result<ImUserConversationRecord> result = factory.newResult(IM_USER_CONVERSATION);
                for (int i = 0; i < keyCount; i++) {
                    String owner = (String) bindings[i * 2];
                    String conversationId = (String) bindings[i * 2 + 1];
                    StoredConversation stored = conversations.get(new TupleKey(owner, conversationId));
                    if (stored != null) {
                        ImUserConversationRecord rec = factory.newRecord(IM_USER_CONVERSATION);
                        rec.setOwnerUserId(stored.ownerUserId());
                        rec.setConversationId(stored.conversationId());
                        rec.setConversationType(stored.chatType());
                        rec.setTargetId(stored.targetId());
                        rec.setReceiveOpt(stored.receiveOpt());
                        rec.setUnreadCount(stored.unreadCount());
                        rec.setPinned(stored.pinned());
                        rec.setAttachedInfo(stored.attachedInfo());
                        rec.setGroupAtType(stored.groupAtType());
                        rec.setAutoCleanup(stored.autoCleanup());
                        rec.setAutoCleanupCycle(stored.cleanupCycle());
                        rec.setLatestCleanupTime(stored.latestCleanupTime());
                        rec.setCreatedAt(stored.createdAt());
                        rec.setUpdatedAt(stored.updatedAt());
                        result.add(rec);
                    }
                }
                return new MockResult[] { new MockResult(result.size(), result) };
            }
            throw new UnsupportedOperationException("Unexpected SQL in test provider: " + sql);
        }
    }

    private static final class NoOpTransactionManager extends AbstractPlatformTransactionManager {

        @Override
        protected Object doGetTransaction() throws TransactionException {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) throws TransactionException {
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) throws TransactionException {
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) throws TransactionException {
        }
    }
}
