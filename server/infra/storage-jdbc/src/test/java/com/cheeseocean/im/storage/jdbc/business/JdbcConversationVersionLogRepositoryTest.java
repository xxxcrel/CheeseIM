package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.ConversationVersionLog;
import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository.VersionLogEntry;
import com.cheeseocean.im.storage.jdbc.config.StorageJdbcDataSourceFactory;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImConversationVersionCursorRecord;
import org.jooq.DSLContext;
import org.jooq.Record2;
import org.jooq.Result;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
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
import java.text.Collator;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_CONVERSATION_VERSION_CURSOR;
import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_CONVERSATION_VERSION_LOG;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link JdbcConversationVersionLogRepository} 批量幂等写入单元测试。
 *
 * @author xxxcrel
 */
class JdbcConversationVersionLogRepositoryTest {

    @Test
    void versionLogEntryShouldNormalizeBlankIdempotencyKeyToNull() {
        VersionLogEntry threeArg = new VersionLogEntry("u1", "s:u1:u2", ConversationVersionOperation.INSERT);
        VersionLogEntry blankArg = new VersionLogEntry("u1", "s:u1:u2", ConversationVersionOperation.UPDATE, "   ");
        VersionLogEntry validArg = new VersionLogEntry(
                "u1", "s:u1:u2", ConversationVersionOperation.READ_STATE_UPDATED, "read:u1:s:u1:u2:5");

        assertNull(threeArg.idempotencyKey());
        assertNull(blankArg.idempotencyKey());
        assertEquals("read:u1:s:u1:u2:5", validArg.idempotencyKey());
    }

    @Test
    void appendBatchShouldInsertAllNewRowsInOneBatchAndDeduplicateAcrossBatchAndRetries() {
        InMemoryVersionLogProvider provider = new InMemoryVersionLogProvider(SQLDialect.POSTGRES);
        JdbcConversationVersionLogRepository repo = repository(provider);

        // 首轮批量：含同批重复键 (u1, k1)、多用户与不同幂等键，应合并为 1 次游标更新批与 1 次日志插入批。
        repo.appendBatch(List.of(
                new VersionLogEntry("u2", "s:u2:u3", ConversationVersionOperation.READ_STATE_UPDATED, "k2"),
                new VersionLogEntry("u1", "s:u1:u2", ConversationVersionOperation.READ_STATE_UPDATED, "k1"),
                new VersionLogEntry("u1", "s:u1:u2", ConversationVersionOperation.READ_STATE_UPDATED, "k1"),
                new VersionLogEntry("u1", "s:u1:u4", ConversationVersionOperation.READ_STATE_UPDATED, "k3")));

        assertEquals(1, provider.cursorUpdateBatchCalls.get());
        assertEquals(1, provider.logInsertBatchCalls.get());
        assertEquals(2L, provider.cursors.get("u1").version);
        assertEquals(1L, provider.cursors.get("u2").version);
        assertEquals(3, provider.logs.size());

        // 重放完全相同的批次：所有幂等键均已存在，不得递增任何游标，也不得发起更新/插入批。
        provider.resetCounters();
        repo.appendBatch(List.of(
                new VersionLogEntry("u1", "s:u1:u2", ConversationVersionOperation.READ_STATE_UPDATED, "k1"),
                new VersionLogEntry("u1", "s:u1:u4", ConversationVersionOperation.READ_STATE_UPDATED, "k3"),
                new VersionLogEntry("u2", "s:u2:u3", ConversationVersionOperation.READ_STATE_UPDATED, "k2")));

        assertEquals(0, provider.cursorUpdateBatchCalls.get());
        assertEquals(0, provider.logInsertBatchCalls.get());
        assertEquals(2L, provider.cursors.get("u1").version);
        assertEquals(1L, provider.cursors.get("u2").version);
        assertEquals(3, provider.logs.size());
    }

    @Test
    void appendBatchShouldMixNullBlankAndIdempotentKeysCleanlyAndPreserveSingleFastPath() {
        InMemoryVersionLogProvider provider = new InMemoryVersionLogProvider(SQLDialect.POSTGRES);
        JdbcConversationVersionLogRepository repo = repository(provider);

        // 单条快路径（通过 appendBatch 传入 1 条带幂等键记录）应直接写入并支持幂等重放。
        repo.appendBatch(List.of(
                new VersionLogEntry("u1", "s:u1:u2", ConversationVersionOperation.READ_STATE_UPDATED, "k-single")));
        assertEquals(1L, provider.cursors.get("u1").version);
        assertEquals(1, provider.logs.size());
        assertEquals("k-single", provider.logs.get(0).idempotencyKey);

        repo.appendBatch(List.of(
                new VersionLogEntry("u1", "s:u1:u2", ConversationVersionOperation.READ_STATE_UPDATED, "k-single")));
        assertEquals(1L, provider.cursors.get("u1").version);
        assertEquals(1, provider.logs.size());

        // 混合场景：u1 含重复键 k-single、2 条空/空白幂等键、1 条新幂等键 k-new；u2 仅有 1 条已存在键先预置后再重放。
        repo.appendIdempotent("u2", "s:u2:u3", ConversationVersionOperation.READ_STATE_UPDATED, "k-u2-existing");
        assertEquals(1L, provider.cursors.get("u2").version);

        provider.resetCounters();
        repo.appendBatch(List.of(
                new VersionLogEntry("u1", "s:u1:u2", ConversationVersionOperation.READ_STATE_UPDATED, "k-single"),
                new VersionLogEntry("u1", "s:u1:u3", ConversationVersionOperation.INSERT, null),
                new VersionLogEntry("u1", "s:u1:u4", ConversationVersionOperation.UPDATE, "   "),
                new VersionLogEntry("u1", "s:u1:u5", ConversationVersionOperation.READ_STATE_UPDATED, "k-new"),
                new VersionLogEntry("u2", "s:u2:u3", ConversationVersionOperation.READ_STATE_UPDATED, "k-u2-existing")));

        // u1 应新增 3 条（2 条 null 键 + 1 条 k-new），version 从 1 升至 4；u2 全部命中幂等键，保持 version=1 不变。
        assertEquals(4L, provider.cursors.get("u1").version);
        assertEquals(1L, provider.cursors.get("u2").version);
        assertEquals(5, provider.logs.size());

        List<StoredLog> u1NullLogs = provider.logs.stream()
                .filter(l -> "u1".equals(l.ownerUserId) && l.idempotencyKey == null)
                .toList();
        assertEquals(2, u1NullLogs.size());
        assertNotNull(provider.logs.stream()
                .filter(l -> "u1".equals(l.ownerUserId) && "k-new".equals(l.idempotencyKey))
                .findFirst()
                .orElse(null));

        ConversationVersionLog singleCheck = repo.appendIdempotent(
                "u1", "s:u1:u5", ConversationVersionOperation.READ_STATE_UPDATED, "k-new");
        assertEquals(4L, singleCheck.getVersion());
    }

    @Test
    void mysqlCollationConflictRollsBackBatchAndAllowsSingleEntryFallback() {
        InMemoryVersionLogProvider provider = new InMemoryVersionLogProvider(SQLDialect.MYSQL);
        JdbcConversationVersionLogRepository repo = repository(provider);
        ConversationVersionLog existing = repo.appendIdempotent(
                "u2", "s:u2:u3", ConversationVersionOperation.READ_STATE_UPDATED, "Café");
        VersionLogEntry healthy = new VersionLogEntry(
                "u1", "s:u1:u2", ConversationVersionOperation.READ_STATE_UPDATED, "new");
        VersionLogEntry equivalent = new VersionLogEntry(
                "u2", "s:u2:u3", ConversationVersionOperation.READ_STATE_UPDATED, "cafe");

        // 数据库按排序规则命中 Café，批量查重保留的数据库原值与入参 cafe 不同。
        DataAccessException conflict = assertThrows(
                DataAccessException.class, () -> repo.appendBatch(List.of(healthy, equivalent)));

        assertTrue(JdbcSqlSupport.isDuplicateKey(conflict));
        assertTrue(repo.findAnchor("u1").isEmpty());
        assertEquals(1L, repo.findAnchor("u2").orElseThrow().version());
        assertEquals(1, provider.logs.size());

        ConversationVersionLog duplicate = repo.appendIdempotent(
                equivalent.ownerUserId(), equivalent.conversationId(), equivalent.operation(), equivalent.idempotencyKey());
        ConversationVersionLog inserted = repo.appendIdempotent(
                healthy.ownerUserId(), healthy.conversationId(), healthy.operation(), healthy.idempotencyKey());

        assertEquals(existing.getId(), duplicate.getId());
        assertEquals(1L, duplicate.getVersion());
        assertEquals(1L, inserted.getVersion());
        assertEquals(2, provider.logs.size());
    }

    @Test
    void singleAppendRejectsOccupiedVersionAndRollsBackCursor() {
        InMemoryVersionLogProvider provider = new InMemoryVersionLogProvider(SQLDialect.POSTGRES);
        JdbcConversationVersionLogRepository repo = repository(provider);
        ConversationVersionLog existing = repo.append("u1", "s:u1:u2", ConversationVersionOperation.INSERT);
        // 模拟游标版本落后于同一序列已存在日志的状态。
        provider.cursors.get("u1").version = 0L;

        DataAccessException conflict = assertThrows(
                DataAccessException.class, () -> repo.append("u1", "s:u1:u3", ConversationVersionOperation.INSERT));

        assertTrue(JdbcSqlSupport.isDuplicateKey(conflict));
        assertEquals(0L, repo.findAnchor("u1").orElseThrow().version());
        assertEquals(1, provider.logs.size());
        assertEquals(existing.getId(), provider.logs.getFirst().logId());
    }

    private static JdbcConversationVersionLogRepository repository(InMemoryVersionLogProvider provider) {
        DSLContext dsl = DSL.using(
                new MockConnection(provider),
                provider.dialect,
                StorageJdbcDataSourceFactory.createJooqSettings(10));
        return new JdbcConversationVersionLogRepository(
                dsl, new TransactionTemplate(new InMemoryTransactionManager(provider)));
    }

    private static final class CursorRow {
        final String ownerUserId;
        final String versionId;
        long version;
        long updatedAt;

        CursorRow(String ownerUserId, String versionId, long version, long updatedAt) {
            this.ownerUserId = ownerUserId;
            this.versionId = versionId;
            this.version = version;
            this.updatedAt = updatedAt;
        }
    }

    private record StoredLog(
            String logId,
            String ownerUserId,
            String versionId,
            long version,
            String conversationId,
            String operation,
            String idempotencyKey,
            long createdAt) {
    }

    private static final class InMemoryVersionLogProvider implements MockDataProvider {

        private final SQLDialect dialect;
        private final Collator keyCollation;
        private final DSLContext factory = DSL.using(SQLDialect.POSTGRES);
        private final Map<String, CursorRow> cursors = new LinkedHashMap<>();
        private final List<StoredLog> logs = new ArrayList<>();
        private final AtomicInteger cursorUpdateBatchCalls = new AtomicInteger();
        private final AtomicInteger logInsertBatchCalls = new AtomicInteger();

        InMemoryVersionLogProvider(SQLDialect dialect) {
            this.dialect = dialect;
            if (dialect == SQLDialect.MYSQL) {
                keyCollation = Collator.getInstance(Locale.ROOT);
                keyCollation.setStrength(Collator.PRIMARY);
            } else {
                keyCollation = null;
            }
        }

        void resetCounters() {
            cursorUpdateBatchCalls.set(0);
            logInsertBatchCalls.set(0);
        }

        @Override
        public MockResult[] execute(MockExecuteContext ctx) throws SQLException {
            String sql = ctx.sql().toLowerCase(Locale.ROOT);
            if (ctx.batchSingle()) {
                return executeBatchSingle(sql, ctx.batchBindings());
            }
            Object[] bindings = ctx.bindings();
            if (sql.startsWith("insert into im_conversation_version_cursor")) {
                String owner = (String) bindings[0];
                int inserted = cursors.containsKey(owner) ? 0 : 1;
                cursors.putIfAbsent(owner, new CursorRow(
                        owner, (String) bindings[1], ((Number) bindings[2]).longValue(), ((Number) bindings[3]).longValue()));
                return new MockResult[] { new MockResult(inserted) };
            }
            if (sql.startsWith("update im_conversation_version_cursor")) {
                if (bindings.length == 2) {
                    long updatedAt = ((Number) bindings[0]).longValue();
                    String owner = (String) bindings[1];
                    CursorRow row = cursors.get(owner);
                    if (row == null) {
                        return new MockResult[] { new MockResult(0) };
                    }
                    row.updatedAt = updatedAt;
                    return new MockResult[] { new MockResult(1) };
                }
                long version = ((Number) bindings[0]).longValue();
                long updatedAt = ((Number) bindings[1]).longValue();
                String owner = (String) bindings[2];
                CursorRow row = cursors.get(owner);
                if (row == null) {
                    return new MockResult[] { new MockResult(0) };
                }
                row.version = version;
                row.updatedAt = updatedAt;
                return new MockResult[] { new MockResult(1) };
            }
            if (sql.contains("from im_conversation_version_cursor")) {
                Result<ImConversationVersionCursorRecord> result = factory.newResult(IM_CONVERSATION_VERSION_CURSOR);
                List<String> owners = new ArrayList<>(bindings.length);
                for (Object b : bindings) {
                    owners.add((String) b);
                }
                owners.sort(String::compareTo);
                for (String owner : owners) {
                    CursorRow row = cursors.get(owner);
                    if (row != null) {
                        ImConversationVersionCursorRecord rec = factory.newRecord(IM_CONVERSATION_VERSION_CURSOR);
                        rec.setOwnerUserId(row.ownerUserId);
                        rec.setVersionId(row.versionId);
                        rec.setVersion(row.version);
                        rec.setUpdatedAt(row.updatedAt);
                        result.add(rec);
                    }
                }
                return new MockResult[] { new MockResult(result.size(), result) };
            }
            if (sql.startsWith("insert into im_conversation_version_log")) {
                StoredLog candidate = toStoredLog(bindings);
                int inserted = insertLog(sql, candidate) ? 1 : 0;
                return new MockResult[] { new MockResult(inserted) };
            }
            if (sql.contains("from im_conversation_version_log") && sql.contains("idempotency_key in")) {
                int ownerCount = countPlaceholdersInClause(sql, "owner_user_id in (");
                List<String> owners = new ArrayList<>(ownerCount);
                for (int i = 0; i < ownerCount; i++) {
                    owners.add((String) bindings[i]);
                }
                List<String> keys = new ArrayList<>(bindings.length - ownerCount);
                for (int i = ownerCount; i < bindings.length; i++) {
                    keys.add((String) bindings[i]);
                }
                Result<Record2<String, String>> result = factory.newResult(
                        IM_CONVERSATION_VERSION_LOG.OWNER_USER_ID,
                        IM_CONVERSATION_VERSION_LOG.IDEMPOTENCY_KEY);
                for (StoredLog log : logs) {
                    if (log.idempotencyKey != null
                            && owners.contains(log.ownerUserId)
                            && keys.stream().anyMatch(key -> idempotencyKeysEqual(key, log.idempotencyKey))) {
                        Record2<String, String> rec = factory.newRecord(
                                IM_CONVERSATION_VERSION_LOG.OWNER_USER_ID,
                                IM_CONVERSATION_VERSION_LOG.IDEMPOTENCY_KEY);
                        rec.set(IM_CONVERSATION_VERSION_LOG.OWNER_USER_ID, log.ownerUserId);
                        rec.set(IM_CONVERSATION_VERSION_LOG.IDEMPOTENCY_KEY, log.idempotencyKey);
                        result.add(rec);
                    }
                }
                return new MockResult[] { new MockResult(result.size(), result) };
            }
            if (sql.contains("from im_conversation_version_log") && sql.contains("idempotency_key = ?")) {
                String owner = (String) bindings[0];
                String key = (String) bindings[1];
                var result = factory.newResult(IM_CONVERSATION_VERSION_LOG);
                for (StoredLog log : logs) {
                    if (owner.equals(log.ownerUserId) && idempotencyKeysEqual(key, log.idempotencyKey)) {
                        var rec = factory.newRecord(IM_CONVERSATION_VERSION_LOG);
                        rec.setLogId(log.logId);
                        rec.setOwnerUserId(log.ownerUserId);
                        rec.setVersionId(log.versionId);
                        rec.setVersion(log.version);
                        rec.setConversationId(log.conversationId);
                        rec.setOperation(log.operation);
                        rec.setIdempotencyKey(log.idempotencyKey);
                        rec.setCreatedAt(log.createdAt);
                        result.add(rec);
                        break;
                    }
                }
                return new MockResult[] { new MockResult(result.size(), result) };
            }
            throw new UnsupportedOperationException("Unexpected SQL in test provider: " + sql);
        }

        private MockResult[] executeBatchSingle(String sql, Object[][] batchBindings) throws SQLException {
            MockResult[] results = new MockResult[batchBindings.length];
            if (sql.startsWith("insert into im_conversation_version_cursor")) {
                for (int i = 0; i < batchBindings.length; i++) {
                    Object[] row = batchBindings[i];
                    String owner = (String) row[0];
                    int inserted = cursors.containsKey(owner) ? 0 : 1;
                    cursors.putIfAbsent(owner, new CursorRow(
                            owner, (String) row[1], ((Number) row[2]).longValue(), ((Number) row[3]).longValue()));
                    results[i] = new MockResult(inserted);
                }
                return results;
            }
            if (sql.startsWith("update im_conversation_version_cursor")) {
                cursorUpdateBatchCalls.incrementAndGet();
                for (int i = 0; i < batchBindings.length; i++) {
                    Object[] row = batchBindings[i];
                    CursorRow cursor = cursors.get((String) row[2]);
                    if (cursor == null) {
                        results[i] = new MockResult(0);
                    } else {
                        cursor.version = ((Number) row[0]).longValue();
                        cursor.updatedAt = ((Number) row[1]).longValue();
                        results[i] = new MockResult(1);
                    }
                }
                return results;
            }
            if (sql.startsWith("insert into im_conversation_version_log")) {
                logInsertBatchCalls.incrementAndGet();
                for (int i = 0; i < batchBindings.length; i++) {
                    StoredLog candidate = toStoredLog(batchBindings[i]);
                    results[i] = new MockResult(insertLog(sql, candidate) ? 1 : 0);
                }
                return results;
            }
            throw new UnsupportedOperationException("Unexpected batch SQL in test provider: " + sql);
        }

        private boolean insertLog(String sql, StoredLog candidate) throws SQLException {
            for (StoredLog existing : logs) {
                boolean sameOwner = existing.ownerUserId.equals(candidate.ownerUserId);
                boolean sameKey = sameOwner && idempotencyKeysEqual(candidate.idempotencyKey, existing.idempotencyKey);
                boolean sameVersion = sameOwner
                        && existing.versionId.equals(candidate.versionId)
                        && existing.version == candidate.version;
                if (existing.logId.equals(candidate.logId) || sameKey || sameVersion) {
                    if (sql.contains("on duplicate key update") || sql.contains("on conflict do nothing")) {
                        return false;
                    }
                    if (dialect == SQLDialect.MYSQL) {
                        throw new SQLException("duplicate version log", "23000", 1062);
                    }
                    throw new SQLException("duplicate version log", "23505");
                }
            }
            logs.add(candidate);
            return true;
        }

        private boolean idempotencyKeysEqual(String left, String right) {
            if (left == null || right == null) {
                return false;
            }
            return keyCollation == null ? left.equals(right) : keyCollation.compare(left, right) == 0;
        }

        private static StoredLog toStoredLog(Object[] bindings) {
            return new StoredLog(
                    (String) bindings[0],
                    (String) bindings[1],
                    (String) bindings[2],
                    ((Number) bindings[3]).longValue(),
                    (String) bindings[4],
                    (String) bindings[5],
                    (String) bindings[6],
                    ((Number) bindings[7]).longValue());
        }

        private static int countPlaceholdersInClause(String sql, String prefix) {
            int start = sql.indexOf(prefix);
            int end = sql.indexOf(')', start + prefix.length());
            String inner = sql.substring(start + prefix.length(), end);
            int count = 0;
            for (int i = 0; i < inner.length(); i++) {
                if (inner.charAt(i) == '?') {
                    count++;
                }
            }
            return count;
        }
    }

    private static final class InMemoryTransactionManager extends AbstractPlatformTransactionManager {

        private final InMemoryVersionLogProvider provider;

        InMemoryTransactionManager(InMemoryVersionLogProvider provider) {
            this.provider = provider;
        }

        @Override
        protected Object doGetTransaction() throws TransactionException {
            Map<String, CursorRow> cursors = new LinkedHashMap<>();
            provider.cursors.forEach((owner, row) -> cursors.put(
                    owner, new CursorRow(row.ownerUserId, row.versionId, row.version, row.updatedAt)));
            return new Snapshot(cursors, List.copyOf(provider.logs));
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) throws TransactionException {
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) throws TransactionException {
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) throws TransactionException {
            Snapshot snapshot = (Snapshot) status.getTransaction();
            provider.cursors.clear();
            provider.cursors.putAll(snapshot.cursors());
            provider.logs.clear();
            provider.logs.addAll(snapshot.logs());
        }

        private record Snapshot(Map<String, CursorRow> cursors, List<StoredLog> logs) {
        }
    }
}
