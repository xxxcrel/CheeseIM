package com.cheeseocean.im.storage.business.mongo.impl;

import com.cheeseocean.im.storage.business.mongo.document.conversation.DeviceConversationDeliveryDoc;
import com.cheeseocean.im.common.core.business.repository.DeviceConversationDeliveryRepository;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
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
}
