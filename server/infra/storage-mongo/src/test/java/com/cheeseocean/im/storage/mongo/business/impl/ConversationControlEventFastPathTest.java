package com.cheeseocean.im.storage.mongo.business.impl;

import com.cheeseocean.im.common.api.enums.ControlEventDeliveryStateEnum;
import com.cheeseocean.im.storage.mongo.business.document.conversation.ConversationControlEventDoc;
import com.mongodb.client.result.UpdateResult;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class ConversationControlEventFastPathTest {

    @Test
    void markDeliveredDirectlyUpdatesOnlyPendingDocuments() {
        MongoTemplate mongoTemplate = mock(MongoTemplate.class);
        when(mongoTemplate.updateFirst(any(Query.class), any(Update.class), eq(ConversationControlEventDoc.class)))
                .thenReturn(UpdateResult.acknowledged(1L, 1L, null));

        ConversationControlEventRepositoryImpl repository = new ConversationControlEventRepositoryImpl(mongoTemplate);
        assertTrue(repository.markDeliveredDirectly("evt-1"));

        ArgumentCaptor<Query> queryCaptor = ArgumentCaptor.forClass(Query.class);
        ArgumentCaptor<Update> updateCaptor = ArgumentCaptor.forClass(Update.class);
        verify(mongoTemplate).updateFirst(queryCaptor.capture(), updateCaptor.capture(), eq(ConversationControlEventDoc.class));

        String queryJson = queryCaptor.getValue().getQueryObject().toJson();
        assertTrue(queryJson.contains("evt-1"));
        assertTrue(queryJson.contains("deliveryStateCode"));

        Document updateObj = updateCaptor.getValue().getUpdateObject();
        Document setDoc = updateObj.get("$set", Document.class);
        Document incDoc = updateObj.get("$inc", Document.class);
        assertNotNull(setDoc);
        assertEquals(ControlEventDeliveryStateEnum.DELIVERED.getCode(), setDoc.get("deliveryStateCode"));
        assertNotNull(setDoc.get("deliveredAt"));
        assertNotNull(incDoc);
        assertEquals(1, incDoc.get("deliveryAttempt"));
    }

    @Test
    void markDeliveredDirectlyRejectsBlankEventId() {
        MongoTemplate mongoTemplate = mock(MongoTemplate.class);
        ConversationControlEventRepositoryImpl repository = new ConversationControlEventRepositoryImpl(mongoTemplate);
        assertFalse(repository.markDeliveredDirectly("  "));
    }

    @Test
    void markDeliveredDirectlyBatchUsesSingleUpdateMultiForPendingIds() {
        MongoTemplate mongoTemplate = mock(MongoTemplate.class);
        when(mongoTemplate.updateMulti(any(Query.class), any(Update.class), eq(ConversationControlEventDoc.class)))
                .thenReturn(UpdateResult.acknowledged(2L, 2L, null));

        ConversationControlEventRepositoryImpl repository = new ConversationControlEventRepositoryImpl(mongoTemplate);
        long modified = repository.markDeliveredDirectlyBatch(List.of("evt-1", "evt-2", "evt-1", " "));

        assertEquals(2L, modified);
        ArgumentCaptor<Query> queryCaptor = ArgumentCaptor.forClass(Query.class);
        verify(mongoTemplate).updateMulti(queryCaptor.capture(), any(Update.class), eq(ConversationControlEventDoc.class));
        String queryJson = queryCaptor.getValue().getQueryObject().toJson();
        assertTrue(queryJson.contains("evt-1"));
        assertTrue(queryJson.contains("evt-2"));
        assertTrue(queryJson.contains("$in"));
    }
}
