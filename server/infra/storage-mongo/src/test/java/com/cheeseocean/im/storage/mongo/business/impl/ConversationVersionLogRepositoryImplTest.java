package com.cheeseocean.im.storage.mongo.business.impl;

import com.cheeseocean.im.common.api.business.domain.ConversationVersionLog;
import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository.ConversationVersionAnchor;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository.VersionLogEntry;
import com.cheeseocean.im.storage.mongo.business.document.conversation.ConversationVersionCursorDoc;
import com.cheeseocean.im.storage.mongo.business.document.conversation.ConversationVersionLogDoc;
import com.cheeseocean.im.storage.mongo.business.transaction.MongoPersistenceTransactionExecutor;
import com.mongodb.MongoBulkWriteException;
import com.mongodb.MongoException;
import com.mongodb.ServerAddress;
import com.mongodb.bulk.BulkWriteError;
import com.mongodb.bulk.BulkWriteResult;
import com.mongodb.bulk.WriteConcernError;
import com.mongodb.client.result.UpdateResult;
import org.bson.BsonDocument;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.BulkOperationException;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.CompoundIndexes;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class ConversationVersionLogRepositoryImplTest {

    @Test
    void repositoryContractShouldExposeVersionStreamOperations() throws Exception {
        assertMethod(ConversationVersionLogRepository.class, ConversationVersionLog.class,
                "append", String.class, String.class, ConversationVersionOperation.class);
        assertMethod(ConversationVersionLogRepository.class, ConversationVersionLog.class,
                "appendIdempotent", String.class, String.class, ConversationVersionOperation.class, String.class);
        assertMethod(ConversationVersionLogRepository.class, Optional.class,
                "findAnchor", String.class);
        assertMethod(ConversationVersionLogRepository.class, Optional.class,
                "findLatest", String.class);
        assertMethod(ConversationVersionLogRepository.class, Optional.class,
                "findEarliest", String.class, String.class);
        assertMethod(ConversationVersionLogRepository.class, List.class,
                "findAfter", String.class, String.class, long.class, int.class);
    }

    @Test
    void conversationVersionLogShouldDeclareTtlAndUniqueIndexes() throws Exception {
        Field field = ConversationVersionLogDoc.class.getDeclaredField("createdAt");
        Indexed indexed = field.getAnnotation(Indexed.class);

        assertNotNull(indexed);
        assertEquals("idx_conversation_version_log_created_at_ttl", indexed.name());
        assertEquals(ConversationVersionLogDoc.VERSION_LOG_TTL_EXPRESSION, indexed.expireAfter());

        CompoundIndexes compoundIndexes = ConversationVersionLogDoc.class.getAnnotation(CompoundIndexes.class);
        assertNotNull(compoundIndexes);
        assertTrue(Arrays.stream(compoundIndexes.value())
                .anyMatch(idx -> "owner_version_id_version".equals(idx.name()) && idx.unique()));
        assertTrue(Arrays.stream(compoundIndexes.value())
                .anyMatch(idx -> "owner_idempotency_key".equals(idx.name()) && idx.unique()));
    }

    @Test
    void appendShouldHandleConcurrentBootstrapDuplicateKeyAndAssignDeterministicIds() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        Map<String, ConversationVersionCursorDoc> cursors = new ConcurrentHashMap<>();
        Map<String, ConversationVersionLogDoc> logs = new ConcurrentHashMap<>();
        AtomicBoolean simulateBootstrapRace = new AtomicBoolean(true);

        when(mongo.findById(eq("u1"), eq(ConversationVersionCursorDoc.class)))
                .thenAnswer(inv -> cursors.get("u1"));
        when(mongo.upsert(any(Query.class), any(Update.class), eq(ConversationVersionCursorDoc.class)))
                .thenAnswer(inv -> {
                    Update update = inv.getArgument(1);
                    Document setOnInsert = (Document) update.getUpdateObject().get("$setOnInsert");
                    ConversationVersionCursorDoc doc = new ConversationVersionCursorDoc();
                    doc.setOwnerUserId("u1");
                    doc.setVersionId(setOnInsert.getString("versionId"));
                    doc.setVersion(((Number) setOnInsert.get("version")).longValue());
                    doc.setUpdatedAt((Instant) setOnInsert.get("updatedAt"));
                    cursors.putIfAbsent("u1", doc);
                    if (simulateBootstrapRace.getAndSet(false)) {
                        throw new DuplicateKeyException("simulated concurrent first upsert");
                    }
                    return mock(UpdateResult.class);
                });
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(ConversationVersionCursorDoc.class)))
                .thenAnswer(inv -> {
                    ConversationVersionCursorDoc doc = cursors.get("u1");
                    if (doc == null) {
                        return null;
                    }
                    doc.setVersion(doc.getVersion() + 1L);
                    doc.setUpdatedAt(Instant.now());
                    return doc;
                });
        when(mongo.insert(any(ConversationVersionLogDoc.class))).thenAnswer(inv -> {
            ConversationVersionLogDoc doc = inv.getArgument(0);
            if (logs.putIfAbsent(doc.getId(), doc) != null) {
                throw new DuplicateKeyException("duplicate version id");
            }
            return doc;
        });

        ConversationVersionLogRepositoryImpl repository = new ConversationVersionLogRepositoryImpl(
                mongo, new MongoPersistenceTransactionExecutor(null, false));
        ConversationVersionLog first = repository.append("u1", "s:u1:u2", ConversationVersionOperation.INSERT);
        ConversationVersionLog second = repository.append("u1", "s:u1:u2", ConversationVersionOperation.UPDATE);

        assertEquals(1L, first.getVersion());
        assertEquals(2L, second.getVersion());
        assertEquals(first.getVersionId(), second.getVersionId());
        assertEquals("u1:" + first.getVersionId() + ":1", first.getId());
        assertEquals("u1:" + second.getVersionId() + ":2", second.getId());

        // 即使日志全部 TTL 过期，findAnchor 仍返回持久化 cursor 锚点。
        logs.clear();
        Optional<ConversationVersionAnchor> anchor = repository.findAnchor("u1");
        assertTrue(anchor.isPresent());
        assertEquals(first.getVersionId(), anchor.get().versionId());
        assertEquals(2L, anchor.get().version());
        assertTrue(anchor.get().updatedAtMillis() > 0L);
    }

    @Test
    void appendIdempotentShouldReuseExistingLogWithoutBumpingCursorAndRecoverOnDuplicateKey() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        ConversationVersionCursorDoc cursor = new ConversationVersionCursorDoc();
        cursor.setOwnerUserId("u1");
        cursor.setVersionId("epoch-1");
        cursor.setVersion(5L);
        cursor.setUpdatedAt(Instant.now());

        ConversationVersionLogDoc existing = new ConversationVersionLogDoc();
        existing.setId("u1:epoch-1:6");
        existing.setOwnerUserId("u1");
        existing.setVersionId("epoch-1");
        existing.setVersion(6L);
        existing.setConversationId("s:u1:u2");
        existing.setOperation(ConversationVersionOperation.READ_STATE_UPDATED);
        existing.setIdempotencyKey("read:u1:s:u1:u2:10");
        existing.setCreatedAt(Instant.now());

        // 场景 1：已存在幂等键时直接返回，不调用 findAndModify 递增 cursor。
        when(mongo.findOne(any(Query.class), eq(ConversationVersionLogDoc.class))).thenReturn(existing);
        ConversationVersionLogRepositoryImpl repository = new ConversationVersionLogRepositoryImpl(
                mongo, new MongoPersistenceTransactionExecutor(null, false));

        ConversationVersionLog reused = repository.appendIdempotent(
                "u1", "s:u1:u2", ConversationVersionOperation.READ_STATE_UPDATED, "read:u1:s:u1:u2:10");
        assertEquals(6L, reused.getVersion());
        verify(mongo, never()).findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(ConversationVersionCursorDoc.class));

        // 场景 2：并发首次插入触发 DuplicateKeyException 时回查并返回胜出记录。
        when(mongo.findById("u1", ConversationVersionCursorDoc.class)).thenReturn(cursor);
        when(mongo.findOne(any(Query.class), eq(ConversationVersionLogDoc.class)))
                .thenReturn(null)
                .thenReturn(existing);
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(ConversationVersionCursorDoc.class))).thenAnswer(inv -> {
            cursor.setVersion(cursor.getVersion() + 1L);
            return cursor;
        });
        when(mongo.insert(any(ConversationVersionLogDoc.class)))
                .thenThrow(new DuplicateKeyException("concurrent idempotency key"));

        ConversationVersionLog recovered = repository.appendIdempotent(
                "u1", "s:u1:u2", ConversationVersionOperation.READ_STATE_UPDATED, "read:u1:s:u1:u2:10");
        assertEquals(6L, recovered.getVersion());
        verify(mongo, times(1)).insert(any(ConversationVersionLogDoc.class));
    }

    @Test
    void findLatestShouldScopeToActiveCursorEpoch() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        ConversationVersionCursorDoc cursor = new ConversationVersionCursorDoc();
        cursor.setOwnerUserId("u1");
        cursor.setVersionId("epoch-2");
        cursor.setVersion(1L);
        when(mongo.findById("u1", ConversationVersionCursorDoc.class)).thenReturn(cursor);
        when(mongo.findOne(any(Query.class), eq(ConversationVersionLogDoc.class))).thenAnswer(inv -> {
            Query query = inv.getArgument(0);
            assertEquals("epoch-2", query.getQueryObject().getString("versionId"));
            ConversationVersionLogDoc doc = new ConversationVersionLogDoc();
            doc.setId("u1:epoch-2:1");
            doc.setOwnerUserId("u1");
            doc.setVersionId("epoch-2");
            doc.setVersion(1L);
            return doc;
        });

        ConversationVersionLogRepositoryImpl repository = new ConversationVersionLogRepositoryImpl(
                mongo, new MongoPersistenceTransactionExecutor(null, false));
        Optional<ConversationVersionLog> latest = repository.findLatest("u1");
        assertTrue(latest.isPresent());
        assertEquals("epoch-2", latest.get().getVersionId());
        assertEquals(1L, latest.get().getVersion());

        when(mongo.findById("u-missing", ConversationVersionCursorDoc.class)).thenReturn(null);
        assertTrue(repository.findAnchor("u-missing").isEmpty());
        assertTrue(repository.findLatest("u-missing").isEmpty());
        verify(mongo, times(1)).findOne(any(Query.class), eq(ConversationVersionLogDoc.class));
    }

    @Test
    void appendBatchShouldDeduplicateAndSkipExistingIdempotencyKeysWithoutBumpingCursor() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        ConversationVersionCursorDoc u2Cursor = new ConversationVersionCursorDoc();
        u2Cursor.setOwnerUserId("u2");
        u2Cursor.setVersionId("vid-u2");
        u2Cursor.setVersion(10L);
        u2Cursor.setUpdatedAt(Instant.now());

        ConversationVersionLogDoc existingU1 = new ConversationVersionLogDoc();
        existingU1.setOwnerUserId("u1");
        existingU1.setIdempotencyKey("read:u1:s:u1:u2:5");
        when(mongo.find(any(Query.class), eq(ConversationVersionLogDoc.class)))
                .thenReturn(List.of(existingU1));
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(ConversationVersionCursorDoc.class)))
                .thenAnswer(inv -> {
                    Query q = inv.getArgument(0);
                    Update u = inv.getArgument(1);
                    String owner = String.valueOf(q.getQueryObject().get("_id"));
                    long delta = ((Number) ((Document) u.getUpdateObject().get("$inc")).get("version")).longValue();
                    assertEquals("u2", owner);
                    assertEquals(2L, delta);
                    u2Cursor.setVersion(u2Cursor.getVersion() + delta);
                    return u2Cursor;
                });

        List<ConversationVersionLogDoc> inserted = new ArrayList<>();
        BulkOperations bulk = mock(BulkOperations.class);
        when(mongo.bulkOps(eq(BulkOperations.BulkMode.ORDERED), eq(ConversationVersionLogDoc.class)))
                .thenReturn(bulk);
        when(bulk.insert(any(Object.class))).thenAnswer(inv -> {
            inserted.add(inv.getArgument(0));
            return bulk;
        });
        when(bulk.execute()).thenReturn(mock(BulkWriteResult.class));

        ConversationVersionLogRepositoryImpl repository = new ConversationVersionLogRepositoryImpl(
                mongo, new MongoPersistenceTransactionExecutor(null, false));
        repository.appendBatch(List.of(
                new VersionLogEntry("u1", "s:u1:u2", ConversationVersionOperation.READ_STATE_UPDATED, "read:u1:s:u1:u2:5"),
                new VersionLogEntry("u2", "s:u2:u3", ConversationVersionOperation.READ_STATE_UPDATED, "read:u2:s:u2:u3:8"),
                new VersionLogEntry("u2", "s:u2:u3", ConversationVersionOperation.READ_STATE_UPDATED, "read:u2:s:u2:u3:8"),
                new VersionLogEntry("u2", "s:u2:u4", ConversationVersionOperation.INSERT, null)));

        verify(mongo, times(1)).findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(ConversationVersionCursorDoc.class));
        assertEquals(12L, u2Cursor.getVersion());
        assertEquals(2, inserted.size());
        assertEquals(11L, inserted.get(0).getVersion());
        assertEquals("read:u2:s:u2:u3:8", inserted.get(0).getIdempotencyKey());
        assertEquals(12L, inserted.get(1).getVersion());
        assertNull(inserted.get(1).getIdempotencyKey());
    }

    @Test
    void appendBatchShouldRecoverOnConcurrentDuplicateKeyAndRespectSingleEntryFastPath() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        ConversationVersionLogDoc existing = new ConversationVersionLogDoc();
        existing.setId("u1:vid-1:1");
        existing.setOwnerUserId("u1");
        existing.setVersionId("vid-1");
        existing.setVersion(1L);
        existing.setConversationId("s:u1:u2");
        existing.setOperation(ConversationVersionOperation.READ_STATE_UPDATED);
        existing.setIdempotencyKey("read:u1:s:u1:u2:1");

        // 1. 单条快路径直接走 appendIdempotent，命中已有键时不递增 cursor。
        when(mongo.findOne(any(Query.class), eq(ConversationVersionLogDoc.class))).thenReturn(existing);
        ConversationVersionLogRepositoryImpl repository = new ConversationVersionLogRepositoryImpl(
                mongo, new MongoPersistenceTransactionExecutor(null, false));
        repository.appendBatch(List.of(
                new VersionLogEntry("u1", "s:u1:u2", ConversationVersionOperation.READ_STATE_UPDATED, "read:u1:s:u1:u2:1")));
        verify(mongo, never()).findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(ConversationVersionCursorDoc.class));

        // 2. 批量插入触发并发 DuplicateKeyException 时回退逐条幂等回查，不向外抛 DuplicateKeyException。
        ConversationVersionCursorDoc u1Cursor = new ConversationVersionCursorDoc();
        u1Cursor.setOwnerUserId("u1");
        u1Cursor.setVersionId("vid-1");
        u1Cursor.setVersion(1L);
        ConversationVersionCursorDoc u2Cursor = new ConversationVersionCursorDoc();
        u2Cursor.setOwnerUserId("u2");
        u2Cursor.setVersionId("vid-2");
        u2Cursor.setVersion(1L);
        when(mongo.find(any(Query.class), eq(ConversationVersionLogDoc.class))).thenReturn(List.of());
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(ConversationVersionCursorDoc.class))).thenAnswer(inv -> {
            Query q = inv.getArgument(0);
            String owner = String.valueOf(q.getQueryObject().get("_id"));
            return "u1".equals(owner) ? u1Cursor : u2Cursor;
        });
        BulkOperations bulk = mock(BulkOperations.class);
        when(mongo.bulkOps(eq(BulkOperations.BulkMode.ORDERED), eq(ConversationVersionLogDoc.class)))
                .thenReturn(bulk);
        when(bulk.insert(any(Object.class))).thenReturn(bulk);
        when(bulk.execute()).thenThrow(new DuplicateKeyException("concurrent owner_idempotency_key"));

        ConversationVersionLogDoc existingU2 = new ConversationVersionLogDoc();
        existingU2.setId("u2:vid-2:2");
        existingU2.setOwnerUserId("u2");
        existingU2.setVersionId("vid-2");
        existingU2.setVersion(2L);
        existingU2.setConversationId("s:u2:u3");
        existingU2.setOperation(ConversationVersionOperation.READ_STATE_UPDATED);
        existingU2.setIdempotencyKey("read:u2:s:u2:u3:2");
        when(mongo.findOne(any(Query.class), eq(ConversationVersionLogDoc.class)))
                .thenReturn(existing)
                .thenReturn(existingU2);

        repository.appendBatch(List.of(
                new VersionLogEntry("u1", "s:u1:u2", ConversationVersionOperation.READ_STATE_UPDATED, "read:u1:s:u1:u2:1"),
                new VersionLogEntry("u2", "s:u2:u3", ConversationVersionOperation.READ_STATE_UPDATED, "read:u2:s:u2:u3:2")));
        verify(bulk, times(1)).execute();
    }

    @Test
    void batchDuplicateRechecksInFreshTransactionAndPreservesCursorContinuity() {
        TransactionalLogStore store = new TransactionalLogStore();
        VersionLogEntry first = keyedEntry("one");
        VersionLogEntry second = keyedEntry("two");
        ConversationVersionLogDoc winner = logDoc(first, 1L);
        when(store.mongo.find(any(Query.class), eq(ConversationVersionLogDoc.class))).thenAnswer(invocation -> {
            assertTrue(store.inTransaction);
            return List.copyOf(store.committedLogs);
        });
        when(store.bulk.execute()).thenAnswer(invocation -> {
            if (store.committedLogs.isEmpty()) {
                store.committedVersion = 1L;
                store.committedLogs.add(winner);
                throw bulkFailure(null, error(11000, 0));
            }
            return mock(BulkWriteResult.class);
        });

        store.repository.appendBatch(List.of(first, second));

        assertEquals(1, store.rollbacks);
        assertEquals(2L, store.committedVersion);
        assertEquals(List.of(1L, 2L), store.committedLogs.stream().map(ConversationVersionLogDoc::getVersion).toList());
        assertEquals(List.of("one", "two"),
                store.committedLogs.stream().map(ConversationVersionLogDoc::getIdempotencyKey).toList());
        verify(store.bulk, times(2)).execute();
    }

    @Test
    void singleDuplicateReadsWinnerAfterCursorRollback() {
        TransactionalLogStore store = new TransactionalLogStore();
        VersionLogEntry entry = keyedEntry("one");
        ConversationVersionLogDoc winner = logDoc(entry, 1L);
        when(store.mongo.findOne(any(Query.class), eq(ConversationVersionLogDoc.class))).thenAnswer(invocation -> {
            if (store.inTransaction) {
                assertEquals(0, store.rollbacks);
                return null;
            }
            assertEquals(1, store.rollbacks);
            return winner;
        });
        when(store.mongo.insert(any(ConversationVersionLogDoc.class))).thenAnswer(invocation -> {
            assertTrue(store.inTransaction);
            store.committedVersion = 1L;
            store.committedLogs.add(winner);
            throw new DuplicateKeyException("concurrent idempotency key");
        });

        ConversationVersionLog recovered = store.repository.appendIdempotent(
                entry.ownerUserId(), entry.conversationId(), entry.operation(), entry.idempotencyKey());

        assertEquals(1L, recovered.getVersion());
        assertEquals(1L, store.committedVersion);
        assertEquals(List.of(winner), store.committedLogs);
        verify(store.mongo, times(1)).findAndModify(
                any(Query.class), any(Update.class), any(FindAndModifyOptions.class), eq(ConversationVersionCursorDoc.class));
    }

    @Test
    void duplicateDoesNotReplayBatchWithUnkeyedEntry() {
        TransactionalLogStore store = new TransactionalLogStore();
        BulkOperationException duplicate = bulkFailure(null, error(11000, 0));
        when(store.bulk.execute()).thenThrow(duplicate);

        assertSame(duplicate, assertThrows(BulkOperationException.class, () -> store.repository.appendBatch(List.of(
                keyedEntry("one"), new VersionLogEntry("u1", "other", ConversationVersionOperation.INSERT)))));
        assertEquals(1, store.rollbacks);
        assertEquals(0L, store.committedVersion);
        verify(store.bulk, times(1)).execute();
    }

    @Test
    void bulkWriteWithAnotherErrorDoesNotRecoverAsDuplicate() {
        List<BulkOperationException> failures = List.of(
                bulkFailure(null, error(11000, 0), error(121, 1)),
                bulkFailure(new WriteConcernError(64, "WriteConcernFailed", "write concern", new BsonDocument()),
                        error(11000, 0)));
        for (BulkOperationException failure : failures) {
            TransactionalLogStore store = new TransactionalLogStore();
            when(store.bulk.execute()).thenThrow(failure);

            assertSame(failure, assertThrows(BulkOperationException.class,
                    () -> store.repository.appendBatch(List.of(keyedEntry("one"), keyedEntry("two")))));
            assertEquals(1, store.rollbacks);
            assertEquals(0L, store.committedVersion);
            verify(store.bulk, times(1)).execute();
        }
    }

    @Test
    void duplicateInOuterMongoTransactionIsPropagatedWithoutLocalRecovery() {
        TransactionalLogStore store = new TransactionalLogStore();
        MongoDatabaseFactory factory = mock(MongoDatabaseFactory.class);
        when(store.mongo.getMongoDatabaseFactory()).thenReturn(factory);
        when(factory.isTransactionActive()).thenReturn(true);
        store.inTransaction = true;
        BulkOperationException duplicate = bulkFailure(null, error(11000, 0));
        when(store.bulk.execute()).thenThrow(duplicate);

        assertSame(duplicate, assertThrows(BulkOperationException.class,
                () -> store.repository.appendBatch(List.of(keyedEntry("one"), keyedEntry("two")))));
        DuplicateKeyException singleDuplicate = new DuplicateKeyException("concurrent idempotency key");
        when(store.mongo.insert(any(ConversationVersionLogDoc.class))).thenThrow(singleDuplicate);

        assertSame(singleDuplicate, assertThrows(DuplicateKeyException.class, () -> store.repository.appendIdempotent(
                "u1", "s:u1:u2", ConversationVersionOperation.READ_STATE_UPDATED, "one")));
        verify(store.template, never()).executeWithoutResult(any());
        verify(store.mongo, times(1)).find(any(Query.class), eq(ConversationVersionLogDoc.class));
        verify(store.mongo, times(1)).findOne(any(Query.class), eq(ConversationVersionLogDoc.class));
        verify(store.bulk, times(1)).execute();
    }

    @Test
    void uncertainCommitDoesNotReexecuteUnkeyedWrites() {
        TransactionalLogStore store = new TransactionalLogStore();
        store.commitUncertain = true;

        assertThrows(IllegalStateException.class, () -> store.repository.appendBatch(List.of(
                keyedEntry("one"), new VersionLogEntry("u1", "other", ConversationVersionOperation.INSERT))));

        assertEquals(2L, store.committedVersion);
        assertEquals(2, store.committedLogs.size());
        verify(store.bulk, times(1)).execute();
    }

    private static VersionLogEntry keyedEntry(String key) {
        return new VersionLogEntry("u1", "s:u1:u2", ConversationVersionOperation.READ_STATE_UPDATED, key);
    }

    private static ConversationVersionLogDoc logDoc(VersionLogEntry entry, long version) {
        ConversationVersionLogDoc doc = new ConversationVersionLogDoc();
        doc.setOwnerUserId(entry.ownerUserId());
        doc.setConversationId(entry.conversationId());
        doc.setOperation(entry.operation());
        doc.setIdempotencyKey(entry.idempotencyKey());
        doc.setVersion(version);
        doc.setVersionId("epoch");
        return doc;
    }

    private static BulkWriteError error(int code, int index) {
        return new BulkWriteError(code, "Mongo write error", new BsonDocument(), index);
    }

    private static BulkOperationException bulkFailure(WriteConcernError writeConcern, BulkWriteError... errors) {
        MongoBulkWriteException cause = new MongoBulkWriteException(
                mock(BulkWriteResult.class), List.of(errors), writeConcern, new ServerAddress(), Set.of());
        return new BulkOperationException(cause.getMessage(), cause);
    }

    private static final class TransactionalLogStore {
        private final MongoTemplate mongo = mock(MongoTemplate.class);
        private final TransactionTemplate template = mock(TransactionTemplate.class);
        private final BulkOperations bulk = mock(BulkOperations.class);
        private final List<ConversationVersionLogDoc> committedLogs = new ArrayList<>();
        private final List<ConversationVersionLogDoc> stagedLogs = new ArrayList<>();
        private final ConversationVersionLogRepositoryImpl repository = new ConversationVersionLogRepositoryImpl(
                mongo, new MongoPersistenceTransactionExecutor(template, true));
        private long committedVersion;
        private long stagedVersion;
        private int rollbacks;
        private boolean inTransaction;
        private boolean commitUncertain;

        private TransactionalLogStore() {
            doAnswer(invocation -> {
                assertFalse(inTransaction);
                inTransaction = true;
                stagedVersion = committedVersion;
                stagedLogs.clear();
                try {
                    Consumer<TransactionStatus> action = invocation.getArgument(0);
                    action.accept(mock(TransactionStatus.class));
                } catch (RuntimeException failure) {
                    rollbacks++;
                    throw failure;
                } finally {
                    inTransaction = false;
                }
                committedVersion = stagedVersion;
                committedLogs.addAll(stagedLogs);
                if (commitUncertain) {
                    MongoException failure = new MongoException("commit result unknown");
                    failure.addLabel(MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL);
                    throw failure;
                }
                return null;
            }).when(template).executeWithoutResult(any());
            when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                    eq(ConversationVersionCursorDoc.class))).thenAnswer(invocation -> {
                assertTrue(inTransaction);
                Update update = invocation.getArgument(1);
                Document inc = (Document) update.getUpdateObject().get("$inc");
                stagedVersion += ((Number) inc.get("version")).longValue();
                ConversationVersionCursorDoc cursor = new ConversationVersionCursorDoc();
                cursor.setVersionId("epoch");
                cursor.setVersion(stagedVersion);
                return cursor;
            });
            when(mongo.bulkOps(BulkOperations.BulkMode.ORDERED, ConversationVersionLogDoc.class)).thenReturn(bulk);
            when(bulk.insert(any(Object.class))).thenAnswer(invocation -> {
                assertTrue(inTransaction);
                stagedLogs.add(invocation.getArgument(0));
                return bulk;
            });
        }
    }

    private static void assertMethod(Class<?> type, Class<?> returnType, String name, Class<?>... parameterTypes)
            throws NoSuchMethodException {
        Method method = type.getMethod(name, parameterTypes);
        assertEquals(returnType, method.getReturnType());
    }
}
