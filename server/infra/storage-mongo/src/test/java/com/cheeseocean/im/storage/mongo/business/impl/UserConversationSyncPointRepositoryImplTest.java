package com.cheeseocean.im.storage.mongo.business.impl;

import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository.ConversationKey;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.storage.mongo.business.document.conversation.UserConversationDoc;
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
    void deletedSeqLockByKeysAndFindMissingViewCandidatesShouldEnforceMonotonicityAndAntiJoin() {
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

        // findMissingViewCandidates 过滤已存在 UserConversationDoc 的会话，仅返回缺失且可证明的同步点。
        UserConversationSyncPointDoc presentSp = new UserConversationSyncPointDoc();
        presentSp.setId("u1:s:u1:present");
        presentSp.setUserId("u1");
        presentSp.setConversationId("s:u1:present");
        presentSp.setMaxSeq(10L);

        UserConversationSyncPointDoc missingActiveSp = new UserConversationSyncPointDoc();
        missingActiveSp.setId("u1:s:u1:missing");
        missingActiveSp.setUserId("u1");
        missingActiveSp.setConversationId("s:u1:missing");
        missingActiveSp.setMaxSeq(102L);
        missingActiveSp.setDeletedSeq(101L);

        UserConversationDoc existingConv = new UserConversationDoc();
        existingConv.setId("u1:s:u1:present");
        existingConv.setOwnerUserId("u1");
        existingConv.setConversationId("s:u1:present");

        when(mongo.find(any(Query.class), eq(UserConversationSyncPointDoc.class)))
                .thenReturn(List.of(presentSp, missingActiveSp));
        when(mongo.find(any(Query.class), eq(UserConversationDoc.class)))
                .thenReturn(List.of(existingConv));

        List<UserConversationSyncPoint> missing = repo.findMissingViewCandidates("u1", 10);
        assertEquals(List.of("s:u1:missing"),
                missing.stream().map(UserConversationSyncPoint::getConversationId).toList());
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
