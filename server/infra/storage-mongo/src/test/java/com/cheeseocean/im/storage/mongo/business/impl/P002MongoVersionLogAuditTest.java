package com.cheeseocean.im.storage.mongo.business.impl;

import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository.VersionLogEntry;
import com.cheeseocean.im.storage.mongo.business.document.conversation.ConversationVersionCursorDoc;
import com.cheeseocean.im.storage.mongo.business.document.conversation.ConversationVersionLogDoc;
import com.cheeseocean.im.storage.mongo.business.transaction.MongoPersistenceTransactionExecutor;
import com.mongodb.bulk.BulkWriteResult;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P0-02 首次上线独立验收探针：验证 MongoDB 批量追加版本日志在同 owner 并发场景下的版本连续性。
 *
 * @author xxxcrel
 */
class P002MongoVersionLogAuditTest {

    @Test
    void probeD5ConcurrentAppendBatchEntriesForSameOwnerMustNotDropLogOrCreateVersionHole() throws Exception {
        Map<String, ConversationVersionCursorDoc> cursors = new ConcurrentHashMap<>();
        ConversationVersionCursorDoc u1Cursor = new ConversationVersionCursorDoc();
        u1Cursor.setOwnerUserId("u1");
        u1Cursor.setVersionId("vid-1");
        u1Cursor.setVersion(0L);
        u1Cursor.setUpdatedAt(Instant.now());
        cursors.put("u1", u1Cursor);

        ConversationVersionCursorDoc u2Cursor = new ConversationVersionCursorDoc();
        u2Cursor.setOwnerUserId("u2");
        u2Cursor.setVersionId("vid-2");
        u2Cursor.setVersion(0L);
        u2Cursor.setUpdatedAt(Instant.now());
        cursors.put("u2", u2Cursor);

        ConversationVersionCursorDoc u3Cursor = new ConversationVersionCursorDoc();
        u3Cursor.setOwnerUserId("u3");
        u3Cursor.setVersionId("vid-3");
        u3Cursor.setVersion(0L);
        u3Cursor.setUpdatedAt(Instant.now());
        cursors.put("u3", u3Cursor);

        Map<String, ConversationVersionLogDoc> logs = new ConcurrentHashMap<>();
        CountDownLatch bothAllocatedU1 = new CountDownLatch(2);

        MongoTemplate mongo = mock(MongoTemplate.class);
        when(mongo.findAndModify(
                any(Query.class),
                any(Update.class),
                any(FindAndModifyOptions.class),
                eq(ConversationVersionCursorDoc.class)))
                .thenAnswer(inv -> {
                    Query q = inv.getArgument(0);
                    Update u = inv.getArgument(1);
                    String ownerId = String.valueOf(q.getQueryObject().get("_id"));
                    Document inc = (Document) u.getUpdateObject().get("$inc");
                    long delta = ((Number) inc.get("version")).longValue();
                    ConversationVersionCursorDoc cur = cursors.get(ownerId);
                    if (cur == null) {
                        return null;
                    }
                    ConversationVersionCursorDoc snapshot;
                    synchronized (cur) {
                        cur.setVersion(cur.getVersion() + delta);
                        snapshot = new ConversationVersionCursorDoc();
                        snapshot.setOwnerUserId(cur.getOwnerUserId());
                        snapshot.setVersionId(cur.getVersionId());
                        snapshot.setVersion(cur.getVersion());
                        snapshot.setUpdatedAt(cur.getUpdatedAt());
                    }
                    if ("u1".equals(ownerId)) {
                        // 强制两线程在 u1 递增后交错再写日志，验证各自持有互不重叠的原子分配区间。
                        bothAllocatedU1.countDown();
                        bothAllocatedU1.await(2, TimeUnit.SECONDS);
                    }
                    return snapshot;
                });

        when(mongo.bulkOps(any(BulkOperations.BulkMode.class), eq(ConversationVersionLogDoc.class)))
                .thenAnswer(inv -> {
                    List<Runnable> ops = new ArrayList<>();
                    BulkOperations bulk = mock(BulkOperations.class);
                    when(bulk.insert(any(Object.class))).thenAnswer(iInv -> {
                        ConversationVersionLogDoc doc = iInv.getArgument(0);
                        ops.add(() -> {
                            if (logs.putIfAbsent(doc.getId(), doc) != null) {
                                throw new DuplicateKeyException("duplicate version log _id=" + doc.getId());
                            }
                        });
                        return bulk;
                    });
                    when(bulk.execute()).thenAnswer(eInv -> {
                        for (Runnable op : ops) {
                            op.run();
                        }
                        return mock(BulkWriteResult.class);
                    });
                    return bulk;
                });

        ConversationVersionLogRepositoryImpl repo = new ConversationVersionLogRepositoryImpl(
                mongo, new MongoPersistenceTransactionExecutor(null, false));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> f1 = pool.submit(() -> repo.appendBatch(List.of(
                    new VersionLogEntry("u1", "s:u1:u2", ConversationVersionOperation.INSERT),
                    new VersionLogEntry("u2", "s:u1:u2", ConversationVersionOperation.INSERT))));
            Future<?> f2 = pool.submit(() -> repo.appendBatch(List.of(
                    new VersionLogEntry("u1", "s:u1:u3", ConversationVersionOperation.INSERT),
                    new VersionLogEntry("u3", "s:u1:u3", ConversationVersionOperation.INSERT))));
            f1.get(5, TimeUnit.SECONDS);
            f2.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        verify(mongo, never()).find(any(Query.class), eq(ConversationVersionCursorDoc.class));
        List<ConversationVersionLogDoc> u1Logs = logs.values().stream()
                .filter(d -> "u1".equals(d.getOwnerUserId()))
                .toList();
        Set<Long> u1Versions = new TreeSet<>();
        Set<String> u1Convs = new TreeSet<>();
        for (ConversationVersionLogDoc doc : u1Logs) {
            u1Versions.add(doc.getVersion());
            u1Convs.add(doc.getConversationId());
        }
        assertEquals(Set.of(1L, 2L), u1Versions,
                "同 owner 并发 appendBatch 不得在 $inc+find 交错下丢失版本 1 并制造永久版本空洞");
        assertEquals(Set.of("s:u1:u2", "s:u1:u3"), u1Convs,
                "两条不同会话的 INSERT 版本日志均必须完整落库");
    }

    @Test
    void appendBatchShouldPreserveIntraBatchOrderHandleBootstrapE11000PropagateBulkErrorAndMeasureOpCount() {
        Map<String, ConversationVersionCursorDoc> cursors = new ConcurrentHashMap<>();
        List<ConversationVersionLogDoc> insertedLogs = new ArrayList<>();
        AtomicInteger findAndModifyCalls = new AtomicInteger();
        AtomicInteger bulkExecuteCalls = new AtomicInteger();
        AtomicBoolean simulateBootstrapRaceOnce = new AtomicBoolean(true);
        AtomicBoolean failBulkInsert = new AtomicBoolean(false);

        MongoTemplate mongo = mock(MongoTemplate.class);
        when(mongo.findAndModify(
                any(Query.class),
                any(Update.class),
                any(FindAndModifyOptions.class),
                eq(ConversationVersionCursorDoc.class)))
                .thenAnswer(inv -> {
                    findAndModifyCalls.incrementAndGet();
                    Query q = inv.getArgument(0);
                    Update u = inv.getArgument(1);
                    String ownerId = String.valueOf(q.getQueryObject().get("_id"));
                    long delta = ((Number) ((Document) u.getUpdateObject().get("$inc")).get("version")).longValue();
                    ConversationVersionCursorDoc cur = cursors.get(ownerId);
                    if (cur == null) {
                        return null;
                    }
                    cur.setVersion(cur.getVersion() + delta);
                    ConversationVersionCursorDoc snap = new ConversationVersionCursorDoc();
                    snap.setOwnerUserId(cur.getOwnerUserId());
                    snap.setVersionId(cur.getVersionId());
                    snap.setVersion(cur.getVersion());
                    snap.setUpdatedAt(cur.getUpdatedAt());
                    return snap;
                });
        when(mongo.upsert(any(Query.class), any(Update.class), eq(ConversationVersionCursorDoc.class)))
                .thenAnswer(inv -> {
                    Query q = inv.getArgument(0);
                    Update u = inv.getArgument(1);
                    String ownerId = String.valueOf(q.getQueryObject().get("_id"));
                    if ("u1".equals(ownerId) && simulateBootstrapRaceOnce.compareAndSet(true, false)) {
                        // 模拟另一并发实例抢先完成 u1 游标初始化并抛 E11000 唯一键冲突。
                        ConversationVersionCursorDoc winner = new ConversationVersionCursorDoc();
                        winner.setOwnerUserId("u1");
                        winner.setVersionId("winner-vid");
                        winner.setVersion(0L);
                        winner.setUpdatedAt(Instant.now());
                        cursors.put("u1", winner);
                        throw new DuplicateKeyException("E11000 duplicate key on cursor u1");
                    }
                    Document onInsert = (Document) u.getUpdateObject().get("$setOnInsert");
                    ConversationVersionCursorDoc doc = new ConversationVersionCursorDoc();
                    doc.setOwnerUserId(ownerId);
                    doc.setVersionId(String.valueOf(onInsert.get("versionId")));
                    doc.setVersion(((Number) onInsert.get("version")).longValue());
                    doc.setUpdatedAt((Instant) onInsert.get("updatedAt"));
                    cursors.putIfAbsent(ownerId, doc);
                    return null;
                });
        when(mongo.bulkOps(eq(BulkOperations.BulkMode.ORDERED), eq(ConversationVersionLogDoc.class)))
                .thenAnswer(inv -> {
                    List<ConversationVersionLogDoc> batch = new ArrayList<>();
                    BulkOperations bulk = mock(BulkOperations.class);
                    when(bulk.insert(any(Object.class))).thenAnswer(i -> {
                        batch.add(i.getArgument(0));
                        return bulk;
                    });
                    when(bulk.execute()).thenAnswer(e -> {
                        bulkExecuteCalls.incrementAndGet();
                        if (failBulkInsert.get()) {
                            throw new IllegalStateException("Injected Mongo bulk log insert failure");
                        }
                        insertedLogs.addAll(batch);
                        return mock(BulkWriteResult.class);
                    });
                    return bulk;
                });

        ConversationVersionLogRepositoryImpl repo = new ConversationVersionLogRepositoryImpl(
                mongo, new MongoPersistenceTransactionExecutor(null, false));
        // 乱序传入 u2(1条) 与 u1(3条)：按升序 owner 原子申请区间，u1 经历并发初始化 E11000 后成功恢复并分配连续 1,2,3。
        repo.appendBatch(List.of(
                new VersionLogEntry("u2", "s:u2:a", ConversationVersionOperation.INSERT),
                new VersionLogEntry("u1", "s:u1:a", ConversationVersionOperation.INSERT),
                new VersionLogEntry("u1", "s:u1:b", ConversationVersionOperation.INSERT),
                new VersionLogEntry("u1", "s:u1:c", ConversationVersionOperation.INSERT)));

        List<ConversationVersionLogDoc> u1Logs = insertedLogs.stream()
                .filter(d -> "u1".equals(d.getOwnerUserId()))
                .toList();
        assertEquals(List.of(1L, 2L, 3L), u1Logs.stream().map(ConversationVersionLogDoc::getVersion).toList());
        assertEquals(List.of("s:u1:a", "s:u1:b", "s:u1:c"),
                u1Logs.stream().map(ConversationVersionLogDoc::getConversationId).toList());
        // 首次冷初始化每个新 owner 多 1 次 miss + insert，稳态热游标 K 个不同 owner 为 K 次 findAndModify + 1 次 bulk insert。
        findAndModifyCalls.set(0);
        bulkExecuteCalls.set(0);
        repo.appendBatch(List.of(
                new VersionLogEntry("u1", "s:u1:d", ConversationVersionOperation.INSERT),
                new VersionLogEntry("u2", "s:u2:b", ConversationVersionOperation.INSERT)));
        assertEquals(2, findAndModifyCalls.get(), "热游标 K=2 个 owner 恰好 K 次原子 findAndModify");
        assertEquals(1, bulkExecuteCalls.get(), "批内全部日志合并为 1 次 ORDERED bulk insert");

        // 游标递增成功但日志批量插入失败：必须显式向上抛错（交给副本集事务回滚，或单节点由全量同步兜底），严禁吞错。
        failBulkInsert.set(true);
        assertThrows(IllegalStateException.class, () -> repo.appendBatch(List.of(
                new VersionLogEntry("u1", "s:u1:fail", ConversationVersionOperation.INSERT),
                new VersionLogEntry("u2", "s:u2:fail", ConversationVersionOperation.INSERT))));
    }
}
