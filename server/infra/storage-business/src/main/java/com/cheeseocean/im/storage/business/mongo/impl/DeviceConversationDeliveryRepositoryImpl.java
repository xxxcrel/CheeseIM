package com.cheeseocean.im.storage.business.mongo.impl;

import com.cheeseocean.im.storage.business.mongo.document.conversation.DeviceConversationDeliveryDoc;
import com.cheeseocean.im.common.core.business.repository.DeviceConversationDeliveryRepository;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.util.List;

/**
 * Mongo 设备送达水位实现，只允许使用 $max 前进。
 *
 * @author xxxcrel
 */
public class DeviceConversationDeliveryRepositoryImpl implements DeviceConversationDeliveryRepository {
    private final MongoTemplate mongoTemplate;

    public DeviceConversationDeliveryRepositoryImpl(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
    }

    @Override
    public void updateDeliveredSeq(String userId, String deviceId, String conversationId, long deliveredSeq) {
        String id = docId(userId, deviceId, conversationId);
        mongoTemplate.upsert(
                Query.query(Criteria.where("_id").is(id)
                        .and("userId").is(userId)
                        .and("deviceId").is(deviceId)
                        .and("conversationId").is(conversationId)),
                buildMaxUpdate(id, userId, deviceId, conversationId, deliveredSeq),
                DeviceConversationDeliveryDoc.class);
    }

    @Override
    public void updateDeliveredSeqBatch(List<DeliveredSeqUpdate> updates) {
        if (updates == null || updates.isEmpty()) {
            return;
        }
        BulkOperations bulk = mongoTemplate.bulkOps(
                BulkOperations.BulkMode.UNORDERED, DeviceConversationDeliveryDoc.class);
        int accepted = 0;
        for (DeliveredSeqUpdate update : updates) {
            if (update == null || update.userId() == null
                    || update.deviceId() == null || update.conversationId() == null) {
                continue;
            }
            String id = docId(update.userId(), update.deviceId(), update.conversationId());
            bulk.upsert(
                    Query.query(Criteria.where("_id").is(id)
                            .and("userId").is(update.userId())
                            .and("deviceId").is(update.deviceId())
                            .and("conversationId").is(update.conversationId())),
                    buildMaxUpdate(id, update.userId(), update.deviceId(),
                            update.conversationId(), update.deliveredSeq()));
            accepted++;
        }
        if (accepted > 0) {
            bulk.execute();
        }
    }

    private static Update buildMaxUpdate(
            String id, String userId, String deviceId,
            String conversationId, long deliveredSeq) {
        return new Update()
                .setOnInsert("_id", id)
                .setOnInsert("userId", userId)
                .setOnInsert("deviceId", deviceId)
                .setOnInsert("conversationId", conversationId)
                .max("deliveredSeq", deliveredSeq);
    }

    private static String docId(String userId, String deviceId, String conversationId) {
        return userId + ":" + deviceId + ":" + conversationId;
    }
}
