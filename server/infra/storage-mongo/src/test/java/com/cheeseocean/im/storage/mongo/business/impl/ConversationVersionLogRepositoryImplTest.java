package com.cheeseocean.im.storage.mongo.business.impl;

import com.cheeseocean.im.common.api.business.domain.ConversationVersionLog;
import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.storage.mongo.business.document.conversation.ConversationVersionCursorDoc;
import com.cheeseocean.im.storage.mongo.business.document.conversation.ConversationVersionLogDoc;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository.ConversationVersionAnchor;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository.VersionLogEntry;
import com.mongodb.bulk.BulkWriteResult;
import com.mongodb.client.result.UpdateResult;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.CompoundIndexes;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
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

        ConversationVersionLogRepositoryImpl repository = new ConversationVersionLogRepositoryImpl(mongo);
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
        ConversationVersionLogRepositoryImpl repository = new ConversationVersionLogRepositoryImpl(mongo);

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

        ConversationVersionLogRepositoryImpl repository = new ConversationVersionLogRepositoryImpl(mongo);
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

        ConversationVersionLogRepositoryImpl repository = new ConversationVersionLogRepositoryImpl(mongo);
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
        ConversationVersionLogRepositoryImpl repository = new ConversationVersionLogRepositoryImpl(mongo);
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

    private static void assertMethod(Class<?> type, Class<?> returnType, String name, Class<?>... parameterTypes)
            throws NoSuchMethodException {
        Method method = type.getMethod(name, parameterTypes);
        assertEquals(returnType, method.getReturnType());
    }
}
