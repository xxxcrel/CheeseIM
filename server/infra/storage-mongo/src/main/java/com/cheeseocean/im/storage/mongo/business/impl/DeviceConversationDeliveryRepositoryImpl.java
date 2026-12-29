package com.cheeseocean.im.storage.mongo.business.impl;

import com.cheeseocean.im.storage.mongo.business.document.conversation.DeviceConversationDeliveryDoc;
import com.cheeseocean.im.common.core.business.repository.DeviceConversationDeliveryRepository;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
    public long findDeliveredSeq(String userId, String deviceId, String conversationId) {
        DeviceConversationDeliveryDoc doc = mongoTemplate.findOne(
                Query.query(Criteria.where("userId").is(userId)
                        .and("deviceId").is(deviceId)
                        .and("conversationId").is(conversationId)),
                DeviceConversationDeliveryDoc.class);
        return doc == null ? 0L : doc.getDeliveredSeq();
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

    @Override
    public Map<String, Long> findMaxDeliveredSeqByUserConversations(List<UserConversationQuery> queries) {
        if (queries == null || queries.isEmpty()) {
            return Map.of();
        }
        Set<UserConversationQuery> unique = new LinkedHashSet<>(queries.size());
        for (UserConversationQuery query : queries) {
            if (query != null
                    && query.userId() != null && !query.userId().isBlank()
                    && query.conversationId() != null && !query.conversationId().isBlank()) {
                unique.add(query);
            }
        }
        if (unique.isEmpty()) {
            return Map.of();
        }
        List<Criteria> pairs = new ArrayList<>(unique.size());
        for (UserConversationQuery query : unique) {
            pairs.add(Criteria.where("userId").is(query.userId())
                    .and("conversationId").is(query.conversationId()));
        }
        Criteria filter = new Criteria().orOperator(pairs.toArray(Criteria[]::new));
        List<DeviceConversationDeliveryDoc> docs = mongoTemplate.find(
                Query.query(filter), DeviceConversationDeliveryDoc.class);
        if (docs == null || docs.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> result = new LinkedHashMap<>();
        for (DeviceConversationDeliveryDoc doc : docs) {
            if (doc != null && doc.getConversationId() != null) {
                result.merge(doc.getConversationId(), doc.getDeliveredSeq(), Math::max);
            }
        }
        return result;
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
