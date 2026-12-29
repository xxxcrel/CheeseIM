package com.cheeseocean.im.storage.mongo.business.impl;

import com.cheeseocean.im.storage.mongo.business.document.conversation.DeviceConversationDeliveryDoc;
import com.cheeseocean.im.common.core.business.repository.DeviceConversationDeliveryRepository;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
class DeviceConversationDeliveryRepositoryImplTest {
    @Test
    void shouldPersistDeviceHighWatermarkWithMongoMax() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        new DeviceConversationDeliveryRepositoryImpl(mongo)
                .updateDeliveredSeq("u2", "ios-1", "s:u1:u2", 12L);

        ArgumentCaptor<Update> update = ArgumentCaptor.forClass(Update.class);
        verify(mongo).upsert(any(Query.class), update.capture(),
                eq(DeviceConversationDeliveryDoc.class));
        Document max = (Document) update.getValue().getUpdateObject().get("$max");
        assertEquals(12L, max.get("deliveredSeq"));
    }

    @Test
    void findDeliveredSeqShouldUseAllDeviceKeyFields() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        DeviceConversationDeliveryRepositoryImpl repository = new DeviceConversationDeliveryRepositoryImpl(mongo);
        DeviceConversationDeliveryDoc doc = new DeviceConversationDeliveryDoc();
        doc.setDeliveredSeq(15L);
        when(mongo.findOne(any(Query.class), eq(DeviceConversationDeliveryDoc.class))).thenReturn(doc).thenReturn(null);

        assertEquals(15L, repository.findDeliveredSeq("u2", "ios", "s:u1:u2"));
        assertEquals(0L, repository.findDeliveredSeq("u2", "web", "s:u1:u2"));

        ArgumentCaptor<Query> query = ArgumentCaptor.forClass(Query.class);
        verify(mongo, times(2)).findOne(query.capture(), eq(DeviceConversationDeliveryDoc.class));
        assertEquals(new Document("userId", "u2").append("deviceId", "ios").append("conversationId", "s:u1:u2"),
                query.getAllValues().getFirst().getQueryObject());
        assertEquals(new Document("userId", "u2").append("deviceId", "web").append("conversationId", "s:u1:u2"),
                query.getAllValues().getLast().getQueryObject());
    }

    @Test
    void shouldPersistBatchWithUnorderedBulkWriteAndMongoMax() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        BulkOperations bulk = mock(BulkOperations.class);
        when(mongo.bulkOps(BulkOperations.BulkMode.UNORDERED, DeviceConversationDeliveryDoc.class))
                .thenReturn(bulk);

        new DeviceConversationDeliveryRepositoryImpl(mongo).updateDeliveredSeqBatch(List.of(
                new DeviceConversationDeliveryRepository.DeliveredSeqUpdate("u1", "ios-1", "s:u1:u2", 12L),
                new DeviceConversationDeliveryRepository.DeliveredSeqUpdate("u2", "android-1", "g:crew", 99L)));

        ArgumentCaptor<Update> updateCaptor = ArgumentCaptor.forClass(Update.class);
        verify(bulk, times(2)).upsert(any(Query.class), updateCaptor.capture());
        verify(bulk, times(1)).execute();
        assertEquals(12L, ((Document) updateCaptor.getAllValues().get(0).getUpdateObject().get("$max")).get("deliveredSeq"));
        assertEquals(99L, ((Document) updateCaptor.getAllValues().get(1).getUpdateObject().get("$max")).get("deliveredSeq"));
    }

    @Test
    void findMaxDeliveredSeqByUserConversationsShouldBatchQueryWithOrOperatorAndAggregateMax() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        DeviceConversationDeliveryRepositoryImpl repo = new DeviceConversationDeliveryRepositoryImpl(mongo);

        DeviceConversationDeliveryDoc ios = new DeviceConversationDeliveryDoc();
        ios.setUserId("u2");
        ios.setDeviceId("ios");
        ios.setConversationId("s:u1:u2");
        ios.setDeliveredSeq(15L);

        DeviceConversationDeliveryDoc android = new DeviceConversationDeliveryDoc();
        android.setUserId("u2");
        android.setDeviceId("android");
        android.setConversationId("s:u1:u2");
        android.setDeliveredSeq(9L);

        DeviceConversationDeliveryDoc web = new DeviceConversationDeliveryDoc();
        web.setUserId("u3");
        web.setDeviceId("web");
        web.setConversationId("s:u1:u3");
        web.setDeliveredSeq(7L);

        when(mongo.find(any(Query.class), eq(DeviceConversationDeliveryDoc.class)))
                .thenReturn(List.of(ios, android, web));

        Map<String, Long> result = repo.findMaxDeliveredSeqByUserConversations(List.of(
                new DeviceConversationDeliveryRepository.UserConversationQuery("u2", "s:u1:u2"),
                new DeviceConversationDeliveryRepository.UserConversationQuery("u3", "s:u1:u3"),
                new DeviceConversationDeliveryRepository.UserConversationQuery("u4", "s:u1:u4"),
                new DeviceConversationDeliveryRepository.UserConversationQuery(" ", "s:u1:u5")));

        ArgumentCaptor<Query> queryCaptor = ArgumentCaptor.forClass(Query.class);
        verify(mongo).find(queryCaptor.capture(), eq(DeviceConversationDeliveryDoc.class));
        Document queryObject = queryCaptor.getValue().getQueryObject();
        assertTrue(queryObject.containsKey("$or"));
        assertEquals(3, ((List<?>) queryObject.get("$or")).size());
        assertEquals(Map.of("s:u1:u2", 15L, "s:u1:u3", 7L), result);

        MongoTemplate unusedMongo = mock(MongoTemplate.class);
        assertTrue(new DeviceConversationDeliveryRepositoryImpl(unusedMongo)
                .findMaxDeliveredSeqByUserConversations(List.of()).isEmpty());
        verify(unusedMongo, never()).find(any(Query.class), eq(DeviceConversationDeliveryDoc.class));
    }
}
