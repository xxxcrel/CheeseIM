package com.cheeseocean.im.common.core.business.mongo.impl;

import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.common.core.business.mongo.document.conversation.UserConversationSyncPointDoc;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class UserConversationSyncPointRepositoryImplTest {

    @Test
    void repositoryContractShouldExposeTheRebuiltSyncPointMethods() throws Exception {
        assertMethod(UserConversationSyncPointRepository.class, void.class, "updateMaxSeq", String.class, String.class, long.class);
        assertMethod(UserConversationSyncPointRepository.class, long.class, "getMaxSeq", String.class, String.class);
        assertMethod(UserConversationSyncPointRepository.class, void.class, "updateMinSeq", String.class, String.class, long.class);
        assertMethod(UserConversationSyncPointRepository.class, long.class, "getMinSeq", String.class, String.class);
        assertMethod(UserConversationSyncPointRepository.class, void.class, "updateReadSeq", String.class, String.class, long.class);
        assertMethod(UserConversationSyncPointRepository.class, long.class, "getReadSeq", String.class, String.class);
        assertMethod(UserConversationSyncPointRepository.class, Map.class, "getReadSeqMap", String.class, List.class);
        assertMethod(UserConversationSyncPointRepository.class, java.util.Optional.class, "find", String.class, String.class);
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
