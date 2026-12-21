package com.cheeseocean.im.storage.mongo.business.impl;

import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository.ConversationKey;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.storage.mongo.business.document.conversation.UserConversationSyncPointDoc;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class UserConversationSyncPointRepositoryImplTest {

    @Test
    void repositoryContractShouldExposeTheRebuiltSyncPointMethods() throws Exception {
        assertMethod(UserConversationSyncPointRepository.class, void.class, "updateMaxSeq", String.class, String.class, long.class);
        assertMethod(UserConversationSyncPointRepository.class, long.class, "getMaxSeq", String.class, String.class);
        assertMethod(UserConversationSyncPointRepository.class, void.class, "updateMinSeq", String.class, String.class, long.class);
        assertMethod(UserConversationSyncPointRepository.class, long.class, "getMinSeq", String.class, String.class);
        assertMethod(UserConversationSyncPointRepository.class, void.class, "updateDeletedSeq", String.class, String.class, long.class);
        assertMethod(UserConversationSyncPointRepository.class, long.class, "getDeletedSeq", String.class, String.class);
        assertMethod(UserConversationSyncPointRepository.class, void.class, "updateReadSeq", String.class, String.class, long.class);
        assertMethod(UserConversationSyncPointRepository.class, long.class, "getReadSeq", String.class, String.class);
        assertMethod(UserConversationSyncPointRepository.class, Map.class, "getReadSeqMap", String.class, List.class);
        assertMethod(UserConversationSyncPointRepository.class, Optional.class, "find", String.class, String.class);
        assertMethod(UserConversationSyncPointRepository.class, List.class, "findByIds", String.class, List.class);
        assertMethod(UserConversationSyncPointRepository.class, List.class, "findByUserId", String.class);
    }

    @Test
    void legacyCreateIfAbsentMethodShouldNoLongerExist() {
        assertMissingMethod(UserConversationSyncPointRepository.class, "createIfAbsent", String.class, String.class);
    }

    @Test
    void readSeqContractShouldBeMonotonic() {
        ReadSeqWindow window = new ReadSeqWindow();

        window.updateReadSeq(12L);
        window.updateReadSeq(7L);

        assertEquals(12L, window.readSeq());
    }

    @Test
    void domainUnreadCountShouldContinueToUseMaxMinusRead() {
        UserConversationSyncPoint checkpoint = new UserConversationSyncPoint();
        checkpoint.setReadSeq(4L);
        checkpoint.setMaxSeq(9L);

        assertEquals(5L, checkpoint.getUnreadCount());
    }

    @Test
    void updateReadSeqBatchShouldFilterOnlyByIdAndUseMongoMaxToAvoidE11000() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        BulkOperations bulk = mock(BulkOperations.class);
        when(mongo.bulkOps(BulkOperations.BulkMode.UNORDERED, UserConversationSyncPointDoc.class))
                .thenReturn(bulk);

        UserConversationSyncPointRepositoryImpl repo = new UserConversationSyncPointRepositoryImpl(mongo);
        repo.updateReadSeqBatch(List.of(
                new UserConversationSyncPointRepository.ReadSeqUpdate("u1", "s:u1:u2", 12L),
                new UserConversationSyncPointRepository.ReadSeqUpdate("u1", "s:u1:u2", 8L)));

        ArgumentCaptor<Query> queryCaptor = ArgumentCaptor.forClass(Query.class);
        ArgumentCaptor<Update> updateCaptor = ArgumentCaptor.forClass(Update.class);
        verify(bulk, times(2)).upsert(queryCaptor.capture(), updateCaptor.capture());
        verify(bulk, times(1)).execute();

        for (Query q : queryCaptor.getAllValues()) {
            Document queryDoc = q.getQueryObject();
            assertEquals("u1:s:u1:u2", queryDoc.get("_id"));
            assertFalse(queryDoc.containsKey("$and"), "过滤条件不得含 readSeq < X，否则旧值会触发 upsert E11000");
            assertFalse(queryDoc.containsKey("readSeq"));
        }
        Document firstMax = (Document) updateCaptor.getAllValues().get(0).getUpdateObject().get("$max");
        Document secondMax = (Document) updateCaptor.getAllValues().get(1).getUpdateObject().get("$max");
        assertEquals(12L, firstMax.get("readSeq"));
        assertEquals(8L, secondMax.get("readSeq"));
    }

    @Test
    void deletedSeqAndLockByKeysShouldPreserveMonotonicityAndLockOrder() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        UserConversationSyncPointRepositoryImpl repo = new UserConversationSyncPointRepositoryImpl(mongo);

        // updateDeletedSeq 必须仅使用 $max("deletedSeq")，不覆写 maxSeq/readSeq/minSeq。
        repo.updateDeletedSeq("u1", "s:u1:u2", 101L);
        ArgumentCaptor<Update> delUpdateCaptor = ArgumentCaptor.forClass(Update.class);
        verify(mongo).upsert(any(Query.class), delUpdateCaptor.capture(), eq(UserConversationSyncPointDoc.class));
        Document delUpdateDoc = delUpdateCaptor.getValue().getUpdateObject();
        assertEquals(101L, ((Document) delUpdateDoc.get("$max")).get("deletedSeq"));
        assertFalse(((Document) delUpdateDoc.get("$max")).containsKey("maxSeq"));

        // lockByKeys 按 (ownerUserId, conversationId) 升序执行 findAndModify(upsert=true, $max("deletedSeq", 0L))。
        when(mongo.findAndModify(
                any(Query.class), any(Update.class), any(FindAndModifyOptions.class), eq(UserConversationSyncPointDoc.class)))
                .thenAnswer(inv -> {
                    Query q = inv.getArgument(0);
                    String id = String.valueOf(q.getQueryObject().get("_id"));
                    String[] parts = id.split(":", 2);
                    UserConversationSyncPointDoc doc = new UserConversationSyncPointDoc();
                    doc.setId(id);
                    doc.setUserId(parts[0]);
                    doc.setConversationId(parts[1]);
                    doc.setDeletedSeq(0L);
                    return doc;
                });
        List<UserConversationSyncPoint> locked = repo.lockByKeys(List.of(
                new ConversationKey("u9", "s:u1:u9"),
                new ConversationKey("u1", "s:u1:u9")));
        assertEquals(List.of("u1", "u9"), locked.stream().map(UserConversationSyncPoint::getUserId).toList());

    }

    @Test
    void rawPagesShouldUseExclusiveIndexedOrderAndBoundedServerLimit() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        UserConversationSyncPointRepositoryImpl repo = new UserConversationSyncPointRepositoryImpl(mongo);
        when(mongo.find(any(Query.class), eq(UserConversationSyncPointDoc.class))).thenReturn(List.of());
        repo.findViewRepairPage("u1", "g:0200", 200);
        ArgumentCaptor<Query> query = ArgumentCaptor.forClass(Query.class);
        verify(mongo).find(query.capture(), eq(UserConversationSyncPointDoc.class));
        assertEquals("u1", query.getValue().getQueryObject().get("userId"));
        assertEquals(new Document("$gt", "g:0200"), query.getValue().getQueryObject().get("conversationId"));
        assertEquals(new Document("conversationId", 1), query.getValue().getSortObject());
        assertEquals(200, query.getValue().getLimit());
        assertEquals("simple", query.getValue().getCollation().orElseThrow().toDocument().get("locale"));
    }

    @Test
    void rawPagesShouldPassExistingViewsAndColdDeletedPointsAcrossRequestBudget() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        UserConversationSyncPointRepositoryImpl repo = new UserConversationSyncPointRepositoryImpl(mongo);
        List<UserConversationSyncPointDoc> points = new java.util.ArrayList<>();
        for (int i = 0; i < 601; i++) {
            UserConversationSyncPointDoc doc = new UserConversationSyncPointDoc();
            doc.setUserId("u1");
            doc.setConversationId(String.format("g:%04d", i));
            doc.setDeletedSeq(10L);
            doc.setMaxSeq(10L);
            points.add(doc);
        }
        when(mongo.find(any(Query.class), eq(UserConversationSyncPointDoc.class))).thenAnswer(inv -> {
            Query query = inv.getArgument(0);
            Document range = (Document) query.getQueryObject().get("conversationId");
            String after = range == null ? null : range.getString("$gt");
            return points.stream().filter(doc -> after == null || doc.getConversationId().compareTo(after) > 0)
                    .limit(query.getLimit()).toList();
        });
        String after = null;
        int count = 0;
        // 两次请求各两页预算，不因已有视图或无 DB 增量的删除项停止。
        for (int request = 0; request < 2; request++) {
            for (int page = 0; page < 2; page++) {
                List<UserConversationSyncPoint> raw = repo.findViewRepairPage("u1", after, 200);
                count += raw.size();
                if (!raw.isEmpty()) {
                    after = raw.getLast().getConversationId();
                }
            }
        }
        assertEquals(601, count);
        assertEquals("g:0600", after);
        assertEquals(List.of(), repo.findViewRepairPage("u1", after, 200));
        assertEquals(200, repo.findViewRepairPage("u1", null, 200).size());
        org.mockito.Mockito.verify(mongo, org.mockito.Mockito.never()).find(any(Query.class),
                eq(com.cheeseocean.im.storage.mongo.business.document.conversation.UserConversationDoc.class));
    }

    @Test
    void checkpointShouldRejectStaleWritersAndAdvanceGenerationOnWrap() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        UserConversationSyncPointRepositoryImpl repo = new UserConversationSyncPointRepositoryImpl(mongo);
        assertEquals(new UserConversationSyncPointRepository.ViewRepairCheckpoint(0, null, 0),
                repo.findViewRepairCheckpoint("u1"));
        when(mongo.updateFirst(any(Query.class), any(Update.class), eq("user_conversation_view_repair")))
                .thenReturn(com.mongodb.client.result.UpdateResult.acknowledged(1, 1L, null))
                .thenReturn(com.mongodb.client.result.UpdateResult.acknowledged(0, 0L, null));
        var expected = new UserConversationSyncPointRepository.ViewRepairCheckpoint(2, "g:0400", 8);
        org.junit.jupiter.api.Assertions.assertTrue(repo.compareAndSetViewRepairCheckpoint("u1", expected, null, true));
        assertFalse(repo.compareAndSetViewRepairCheckpoint("u1", expected, "s:u1:u2", false));
        ArgumentCaptor<Query> query = ArgumentCaptor.forClass(Query.class);
        ArgumentCaptor<Update> update = ArgumentCaptor.forClass(Update.class);
        verify(mongo, times(2)).updateFirst(query.capture(), update.capture(), eq("user_conversation_view_repair"));
        assertEquals(8L, query.getAllValues().getFirst().getQueryObject().get("revision"));
        Document set = (Document) update.getAllValues().getFirst().getUpdateObject().get("$set");
        assertEquals(9L, set.get("revision"));
        assertEquals(3L, set.get("generation"));
        org.junit.jupiter.api.Assertions.assertNull(set.get("afterConversationId"));
    }

    @Test
    void checkpointShouldPersistAcrossAdapterInstancesAndInitializeConditionally() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        var initial = new UserConversationSyncPointRepository.ViewRepairCheckpoint(0, null, 0);
        when(mongo.upsert(any(Query.class), any(Update.class), eq("user_conversation_view_repair")))
                .thenReturn(com.mongodb.client.result.UpdateResult.acknowledged(0, 0L, new org.bson.BsonString("u1")));
        var first = new UserConversationSyncPointRepositoryImpl(mongo);
        org.junit.jupiter.api.Assertions.assertTrue(first.compareAndSetViewRepairCheckpoint("u1", initial, "g:0400", false));
        ArgumentCaptor<Query> query = ArgumentCaptor.forClass(Query.class);
        ArgumentCaptor<Update> update = ArgumentCaptor.forClass(Update.class);
        verify(mongo).upsert(query.capture(), update.capture(), eq("user_conversation_view_repair"));
        assertEquals(0L, query.getValue().getQueryObject().get("revision"));
        Document persisted = new Document((Document) update.getValue().getUpdateObject().get("$set"));
        when(mongo.findById("u1", Document.class, "user_conversation_view_repair")).thenReturn(persisted);
        var second = new UserConversationSyncPointRepositoryImpl(mongo);
        assertEquals(new UserConversationSyncPointRepository.ViewRepairCheckpoint(0, "g:0400", 1),
                second.findViewRepairCheckpoint("u1"));
    }

    @Test
    void initialCheckpointConflictAndUnchangedCursorShouldNotOverwriteProgress() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        UserConversationSyncPointRepositoryImpl repo = new UserConversationSyncPointRepositoryImpl(mongo);
        var empty = new UserConversationSyncPointRepository.ViewRepairCheckpoint(0, null, 0);
        assertFalse(repo.compareAndSetViewRepairCheckpoint("u1", empty, null, false));
        org.mockito.Mockito.verifyNoInteractions(mongo);
        when(mongo.upsert(any(Query.class), any(Update.class), eq("user_conversation_view_repair")))
                .thenThrow(new org.springframework.dao.DuplicateKeyException("competing initialization"));
        assertFalse(repo.compareAndSetViewRepairCheckpoint("u1", empty, "g:0200", false));
    }

    private static void assertMethod(Class<?> type, Class<?> returnType, String name, Class<?>... parameterTypes)
            throws Exception {
        Method method = type.getMethod(name, parameterTypes);
        assertEquals(returnType, method.getReturnType(), () -> "Unexpected return type for " + name);
    }

    private static void assertMissingMethod(Class<?> type, String name, Class<?>... parameterTypes) {
        assertThrows(NoSuchMethodException.class, () -> type.getMethod(name, parameterTypes));
    }

    private static final class ReadSeqWindow {
        private long readSeq;

        void updateReadSeq(long nextReadSeq) {
            readSeq = Math.max(readSeq, nextReadSeq);
        }

        long readSeq() {
            return readSeq;
        }
    }
}
