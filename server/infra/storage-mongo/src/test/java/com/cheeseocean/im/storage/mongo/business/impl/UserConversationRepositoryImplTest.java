package com.cheeseocean.im.storage.mongo.business.impl;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository.ConversationKey;
import com.cheeseocean.im.storage.mongo.business.document.conversation.UserConversationDoc;
import com.mongodb.bulk.BulkWriteError;
import com.mongodb.bulk.BulkWriteResult;
import com.mongodb.bulk.BulkWriteUpsert;
import com.mongodb.client.result.UpdateResult;
import org.bson.BsonDocument;
import org.bson.BsonString;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.BulkOperationException;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.lang.reflect.Method;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link UserConversationRepositoryImpl} 契约与条件插入返回语义测试。
 *
 * @author xxxcrel
 */
class UserConversationRepositoryImplTest {

    @Test
    void repositoryContractShouldExposeTheRebuiltConversationMethods() throws Exception {
        assertMethod(UserConversationRepository.class, boolean.class, "createIfAbsent", UserConversation.class);
        assertMethod(UserConversationRepository.class, List.class, "createIfAbsentBatch", List.class);
        assertMethod(UserConversationRepository.class, Set.class, "findExistingKeys", Collection.class);
        assertMethod(UserConversationRepository.class, void.class, "saveAll", List.class);
        assertMethod(UserConversationRepository.class, void.class, "updateFields", String.class, String.class, Map.class);
        assertMethod(UserConversationRepository.class, void.class, "updateBatchFields", List.class, String.class, Map.class);
        assertMethod(UserConversationRepository.class, UserConversation.class, "findOne", String.class, String.class);
        assertMethod(UserConversationRepository.class, List.class, "findByIds", String.class, List.class);
        assertMethod(UserConversationRepository.class, List.class, "findAll", String.class);
        assertMethod(UserConversationRepository.class, List.class, "findConversationIds", String.class);
        assertMethod(UserConversationRepository.class, List.class, "findPinnedConversationIds", String.class);
    }

    @Test
    void legacyConversationRepositoryMethodsShouldNoLongerExist() {
        assertMissingMethod(UserConversationRepository.class, "insertIfAbsent", UserConversation.class);
        assertMissingMethod(UserConversationRepository.class, "insertIfAbsentBatch", List.class);
        assertMissingMethod(UserConversationRepository.class, "clearUnread", String.class, String.class);
        assertMissingMethod(UserConversationRepository.class, "getReceiveOption", String.class, String.class);
        assertMissingMethod(UserConversationRepository.class, "setReceiveOption", String.class, String.class, int.class);
        assertMissingMethod(UserConversationRepository.class, "upsertFields", String.class, String.class, int.class, String.class, Map.class);
    }

    @Test
    void createIfAbsentShouldReportTrueOnlyWhenUpsertActuallyInserted() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        UserConversationRepositoryImpl repo = new UserConversationRepositoryImpl(mongo);
        UserConversation conv = conversation("u1", "s:u1:u2");

        when(mongo.upsert(any(Query.class), any(Update.class), eq(UserConversationDoc.class)))
                .thenReturn(UpdateResult.acknowledged(0L, 0L, new BsonString("u1:s:u1:u2")))
                .thenReturn(UpdateResult.acknowledged(1L, 0L, null))
                .thenThrow(new DuplicateKeyException("E11000 duplicate key"));

        assertTrue(repo.createIfAbsent(conv));
        assertFalse(repo.createIfAbsent(conv));
        assertFalse(repo.createIfAbsent(conv));
    }

    @Test
    void createIfAbsentBatchShouldReturnOnlyUpsertedKeysIncludingDuplicateKeyRace() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        BulkOperations bulkOps = mock(BulkOperations.class);
        when(mongo.bulkOps(BulkOperations.BulkMode.UNORDERED, UserConversationDoc.class)).thenReturn(bulkOps);
        when(bulkOps.upsert(any(Query.class), any(Update.class))).thenReturn(bulkOps);

        BulkWriteResult partialResult = mock(BulkWriteResult.class);
        when(partialResult.getUpserts()).thenReturn(List.of(
                new BulkWriteUpsert(1, new BsonString("u2:s:u1:u2"))));
        BulkOperationException duplicateRace = mock(BulkOperationException.class);
        when(duplicateRace.getErrors()).thenReturn(List.of(
                new BulkWriteError(11000, "E11000", new BsonDocument(), 0)));
        when(duplicateRace.getResult()).thenReturn(partialResult);
        when(bulkOps.execute()).thenThrow(duplicateRace);

        UserConversationRepositoryImpl repo = new UserConversationRepositoryImpl(mongo);
        List<ConversationKey> inserted = repo.createIfAbsentBatch(List.of(
                conversation("u1", "s:u1:u2"),
                conversation("u2", "s:u1:u2")));

        assertEquals(List.of(new ConversationKey("u2", "s:u1:u2")), inserted);
    }

    @Test
    void findExistingKeysShouldMapProjectedDocumentsToConversationKeys() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        UserConversationDoc doc = new UserConversationDoc();
        doc.setOwnerUserId("u1");
        doc.setConversationId("s:u1:u2");
        when(mongo.find(any(Query.class), eq(UserConversationDoc.class))).thenReturn(List.of(doc));

        UserConversationRepositoryImpl repo = new UserConversationRepositoryImpl(mongo);
        Set<ConversationKey> found = repo.findExistingKeys(List.of(
                new ConversationKey("u1", "s:u1:u2"),
                new ConversationKey("u2", "s:u1:u2")));

        assertEquals(Set.of(new ConversationKey("u1", "s:u1:u2")), found);
    }

    private static UserConversation conversation(String owner, String convId) {
        UserConversation c = new UserConversation();
        c.setOwnerUserId(owner);
        c.setConversationId(convId);
        c.setChatType(1);
        c.setTargetId("peer");
        return c;
    }

    private static void assertMethod(Class<?> type, Class<?> returnType, String name, Class<?>... parameterTypes)
            throws Exception {
        Method method = type.getMethod(name, parameterTypes);
        assertEquals(returnType, method.getReturnType(), () -> "Unexpected return type for " + name);
    }

    private static void assertMissingMethod(Class<?> type, String name, Class<?>... parameterTypes) {
        assertThrows(NoSuchMethodException.class, () -> type.getMethod(name, parameterTypes));
    }
}
