package com.cheeseocean.im.storage.mongo.business.impl;

import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.storage.mongo.business.document.conversation.UserConversationSyncPointDoc;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.mongodb.client.result.UpdateResult;
import org.bson.Document;
import org.springframework.data.domain.Sort;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Collation;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * {@link UserConversationSyncPointRepository} 的 MongoDB 实现。
 *
 * @author xxxcrel
 */
public class UserConversationSyncPointRepositoryImpl implements UserConversationSyncPointRepository {

    private final MongoTemplate mongoTemplate;

    public UserConversationSyncPointRepositoryImpl(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
    }

    @Override
    public void updateReadSeq(String userId, String conversationId, long readSeq) {
        updateReadSeqBatch(List.of(new ReadSeqUpdate(userId, conversationId, readSeq)));
    }

    @Override
    public void updateReadSeqBatch(List<ReadSeqUpdate> updates) {
        if (updates == null || updates.isEmpty()) {
            return;
        }
        // 只按 _id 过滤并用 $max 单调推进，彻底避免乱序/重复 readSeq 触发 upsert E11000。
        BulkOperations bulk = mongoTemplate.bulkOps(
                BulkOperations.BulkMode.UNORDERED, UserConversationSyncPointDoc.class);
        int accepted = 0;
        for (ReadSeqUpdate update : updates) {
            if (update == null || update.userId() == null || update.conversationId() == null) {
                continue;
            }
            if (update.readSeq() < 0L) {
                throw new IllegalArgumentException("readSeq must not be negative: " + update.readSeq());
            }
            String id = docId(update.userId(), update.conversationId());
            Query query = Query.query(Criteria.where("_id").is(id)
                    .and("userId").is(update.userId())
                    .and("conversationId").is(update.conversationId()));
            Update mongoUpdate = new Update()
                    .setOnInsert("_id", id)
                    .setOnInsert("userId", update.userId())
                    .setOnInsert("conversationId", update.conversationId())
                    .setOnInsert("maxSeq", 0L)
                    .setOnInsert("minSeq", 0L)
                    .setOnInsert("deletedSeq", 0L)
                    .max("readSeq", update.readSeq());
            bulk.upsert(query, mongoUpdate);
            accepted++;
        }
        if (accepted > 0) {
            bulk.execute();
        }
    }

    @Override
    public long getMaxSeq(String userId, String conversationId) {
        return find(userId, conversationId)
                .map(UserConversationSyncPoint::getMaxSeq)
                .orElse(0L);
    }

    @Override
    public void updateMaxSeq(String userId, String conversationId, long maxSeq) {
        updateMaxSeqBatch(List.of(new MaxSeqUpdate(userId, conversationId, maxSeq)));
    }

    @Override
    public void updateMaxSeqBatch(List<MaxSeqUpdate> updates) {
        if (updates == null || updates.isEmpty()) {
            return;
        }
        BulkOperations bulk = mongoTemplate.bulkOps(
                BulkOperations.BulkMode.UNORDERED, UserConversationSyncPointDoc.class);
        int accepted = 0;
        for (MaxSeqUpdate update : updates) {
            if (update == null || update.userId() == null || update.conversationId() == null) {
                continue;
            }
            if (update.maxSeq() < 0L) {
                throw new IllegalArgumentException("maxSeq must not be negative: " + update.maxSeq());
            }
            String id = docId(update.userId(), update.conversationId());
            Query query = Query.query(Criteria.where("_id").is(id)
                    .and("userId").is(update.userId())
                    .and("conversationId").is(update.conversationId()));
            Update mongoUpdate = new Update()
                    .setOnInsert("_id", id)
                    .setOnInsert("userId", update.userId())
                    .setOnInsert("conversationId", update.conversationId())
                    .setOnInsert("minSeq", 0L)
                    .setOnInsert("readSeq", 0L)
                    .setOnInsert("deletedSeq", 0L)
                    .max("maxSeq", update.maxSeq());
            bulk.upsert(query, mongoUpdate);
            accepted++;
        }
        if (accepted > 0) {
            bulk.execute();
        }
    }

    @Override
    public long getMinSeq(String userId, String conversationId) {
        return find(userId, conversationId)
                .map(UserConversationSyncPoint::getMinSeq)
                .orElse(0L);
    }

    @Override
    public void updateMinSeq(String userId, String conversationId, long minSeq) {
        if (minSeq < 0L) {
            throw new IllegalArgumentException("minSeq must not be negative: " + minSeq);
        }
        String id = docId(userId, conversationId);
        Query query = Query.query(Criteria.where("_id").is(id)
                .and("userId").is(userId)
                .and("conversationId").is(conversationId));
        Update update = new Update()
                .setOnInsert("_id", id)
                .setOnInsert("userId", userId)
                .setOnInsert("conversationId", conversationId)
                .setOnInsert("maxSeq", 0L)
                .setOnInsert("readSeq", 0L)
                .setOnInsert("deletedSeq", 0L)
                .set("minSeq", minSeq);
        mongoTemplate.upsert(query, update, UserConversationSyncPointDoc.class);
    }

    @Override
    public long getDeletedSeq(String userId, String conversationId) {
        return find(userId, conversationId)
                .map(UserConversationSyncPoint::getDeletedSeq)
                .orElse(0L);
    }

    @Override
    public void updateDeletedSeq(String userId, String conversationId, long deletedSeq) {
        if (userId == null || userId.isBlank() || conversationId == null || conversationId.isBlank()) {
            return;
        }
        if (deletedSeq < 0L) {
            throw new IllegalArgumentException("deletedSeq must not be negative: " + deletedSeq);
        }
        String id = docId(userId, conversationId);
        Query query = Query.query(Criteria.where("_id").is(id)
                .and("userId").is(userId)
                .and("conversationId").is(conversationId));
        Update update = new Update()
                .setOnInsert("_id", id)
                .setOnInsert("userId", userId)
                .setOnInsert("conversationId", conversationId)
                .setOnInsert("readSeq", 0L)
                .setOnInsert("maxSeq", 0L)
                .setOnInsert("minSeq", 0L)
                .max("deletedSeq", deletedSeq);
        mongoTemplate.upsert(query, update, UserConversationSyncPointDoc.class);
    }

    @Override
    public long getReadSeq(String userId, String conversationId) {
        return find(userId, conversationId)
                .map(UserConversationSyncPoint::getReadSeq)
                .orElse(0L);
    }

    @Override
    public Map<String, Long> getReadSeqMap(String userId, List<String> conversationIds) {
        if (conversationIds == null || conversationIds.isEmpty()) {
            return new LinkedHashMap<>();
        }
        List<String> dedupedIds = dedupeConversationIds(conversationIds);
        if (dedupedIds.isEmpty()) {
            return new LinkedHashMap<>();
        }
        // 缺失记录按 0L 填充，调用方不需要再自己补默认值。
        Map<String, Long> readSeqMap = dedupedIds.stream()
                .collect(Collectors.toMap(
                        conversationId -> conversationId,
                        conversationId -> 0L,
                        (left, right) -> left,
                        LinkedHashMap::new
                ));
        Query query = Query.query(Criteria.where("userId").is(userId).and("conversationId").in(dedupedIds));
        mongoTemplate.find(query, UserConversationSyncPointDoc.class)
                .forEach(doc -> readSeqMap.put(doc.getConversationId(), doc.getReadSeq()));
        return readSeqMap;
    }

    @Override
    public Optional<UserConversationSyncPoint> find(String userId, String conversationId) {
        Query query = Query.query(Criteria.where("userId").is(userId).and("conversationId").is(conversationId));
        return Optional.ofNullable(mongoTemplate.findOne(query, UserConversationSyncPointDoc.class))
                .map(this::toDomain);
    }

    @Override
    public List<UserConversationSyncPoint> findByIds(String userId, List<String> conversationIds) {
        if (conversationIds == null || conversationIds.isEmpty()) {
            return new ArrayList<>();
        }
        List<String> dedupedIds = dedupeConversationIds(conversationIds);
        if (dedupedIds.isEmpty()) {
            return new ArrayList<>();
        }
        // 保留入参顺序，便于上层按原会话列表回填未读/水位信息。
        Query query = Query.query(Criteria.where("userId").is(userId).and("conversationId").in(dedupedIds));
        Map<String, UserConversationSyncPoint> syncPointMap = mongoTemplate.find(query, UserConversationSyncPointDoc.class)
                .stream()
                .map(this::toDomain)
                .collect(Collectors.toMap(
                        UserConversationSyncPoint::getConversationId,
                        syncPoint -> syncPoint,
                        (left, right) -> left,
                        LinkedHashMap::new
                ));
        return dedupedIds.stream()
                .map(syncPointMap::get)
                .filter(Objects::nonNull)
                .collect(Collectors.toCollection(ArrayList::new));
    }

    @Override
    public List<UserConversationSyncPoint> findByKeys(Collection<UserConversationRepository.ConversationKey> keys) {
        if (keys == null || keys.isEmpty()) {
            return new ArrayList<>();
        }
        List<String> docIds = new ArrayList<>(keys.size());
        Set<String> seen = new LinkedHashSet<>(keys.size());
        for (UserConversationRepository.ConversationKey key : keys) {
            if (key == null
                    || key.ownerUserId() == null || key.ownerUserId().isBlank()
                    || key.conversationId() == null || key.conversationId().isBlank()) {
                continue;
            }
            String id = docId(key.ownerUserId(), key.conversationId());
            if (seen.add(id)) {
                docIds.add(id);
            }
        }
        if (docIds.isEmpty()) {
            return new ArrayList<>();
        }
        Query query = Query.query(Criteria.where("_id").in(docIds));
        return mongoTemplate.find(query, UserConversationSyncPointDoc.class).stream()
                .map(this::toDomain)
                .collect(Collectors.toCollection(ArrayList::new));
    }

    @Override
    public List<UserConversationSyncPoint> lockByKeys(Collection<UserConversationRepository.ConversationKey> keys) {
        if (keys == null || keys.isEmpty()) {
            return new ArrayList<>();
        }
        Set<UserConversationRepository.ConversationKey> unique = new LinkedHashSet<>(keys.size());
        for (UserConversationRepository.ConversationKey key : keys) {
            if (key != null
                    && key.ownerUserId() != null && !key.ownerUserId().isBlank()
                    && key.conversationId() != null && !key.conversationId().isBlank()) {
                unique.add(key);
            }
        }
        if (unique.isEmpty()) {
            return new ArrayList<>();
        }
        List<UserConversationRepository.ConversationKey> sorted = new ArrayList<>(unique);
        sorted.sort(Comparator.comparing(UserConversationRepository.ConversationKey::ownerUserId)
                .thenComparing(UserConversationRepository.ConversationKey::conversationId));
        List<UserConversationSyncPoint> result = new ArrayList<>(sorted.size());
        for (UserConversationRepository.ConversationKey key : sorted) {
            UserConversationSyncPointDoc locked = lockSingleKey(key.ownerUserId(), key.conversationId());
            if (locked != null) {
                result.add(toDomain(locked));
            }
        }
        return result;
    }

    /** 原始页复用用户会话联合索引，水位和视图过滤由业务在有界页内执行。 */
    @Override
    public List<UserConversationSyncPoint> findViewRepairPage(String userId, String afterConversationId, int limit) {
        if (userId == null || userId.isBlank() || limit <= 0) {
            return List.of();
        }
        Criteria criteria = Criteria.where("userId").is(userId);
        if (afterConversationId != null) {
            criteria = criteria.and("conversationId").gt(afterConversationId);
        }
        Query query = Query.query(criteria)
                .with(Sort.by("conversationId"))
                .collation(Collation.simple())
                .limit(Math.min(limit, 1_000));
        return mongoTemplate.find(query, UserConversationSyncPointDoc.class).stream()
                .map(this::toDomain).toList();
    }

    @Override
    public ViewRepairCheckpoint findViewRepairCheckpoint(String userId) {
        Document doc = mongoTemplate.findById(userId, Document.class, "user_conversation_view_repair");
        if (doc == null) {
            return new ViewRepairCheckpoint(0L, null, 0L);
        }
        return new ViewRepairCheckpoint(((Number) doc.get("generation")).longValue(),
                doc.getString("afterConversationId"), ((Number) doc.get("revision")).longValue());
    }

    /** 单文档 CAS 跨实例保护进度；初始化竞争以唯一 _id 拒绝旧写。 */
    @Override
    public boolean compareAndSetViewRepairCheckpoint(String userId, ViewRepairCheckpoint expected,
                                                     String afterConversationId, boolean wrapped) {
        Objects.requireNonNull(expected, "expected");
        if (!wrapped && Objects.equals(expected.afterConversationId(), afterConversationId)) {
            return false;
        }
        long revision = Math.addExact(expected.revision(), 1L);
        long generation = wrapped ? Math.addExact(expected.generation(), 1L) : expected.generation();
        Query query = Query.query(Criteria.where("_id").is(userId).and("revision").is(expected.revision())
                .and("generation").is(expected.generation())
                .and("afterConversationId").is(expected.afterConversationId()));
        Update update = new Update().set("userId", userId).set("revision", revision)
                .set("generation", generation).set("afterConversationId", wrapped ? null : afterConversationId);
        boolean initial = expected.equals(new ViewRepairCheckpoint(0L, null, 0L));
        try {
            UpdateResult result = initial
                    ? mongoTemplate.upsert(query, update, "user_conversation_view_repair")
                    : mongoTemplate.updateFirst(query, update, "user_conversation_view_repair");
            return result.getModifiedCount() == 1L || result.getUpsertedId() != null;
        } catch (DuplicateKeyException conflict) {
            return false;
        }
    }

    @Override
    public List<UserConversationSyncPoint> findByUserId(String userId) {
        Query query = Query.query(Criteria.where("userId").is(userId));
        return mongoTemplate.find(query, UserConversationSyncPointDoc.class).stream()
                .map(this::toDomain)
                .collect(Collectors.toCollection(ArrayList::new));
    }

    private UserConversationSyncPointDoc lockSingleKey(String userId, String conversationId) {
        String id = docId(userId, conversationId);
        Query query = Query.query(Criteria.where("_id").is(id)
                .and("userId").is(userId)
                .and("conversationId").is(conversationId));
        Update update = new Update()
                .setOnInsert("_id", id)
                .setOnInsert("userId", userId)
                .setOnInsert("conversationId", conversationId)
                .setOnInsert("readSeq", 0L)
                .setOnInsert("maxSeq", 0L)
                .setOnInsert("minSeq", 0L)
                .max("deletedSeq", 0L);
        FindAndModifyOptions options = FindAndModifyOptions.options().upsert(true).returnNew(true);
        try {
            return mongoTemplate.findAndModify(query, update, options, UserConversationSyncPointDoc.class);
        } catch (DuplicateKeyException ignored) {
            return mongoTemplate.findAndModify(query, update,
                    FindAndModifyOptions.options().returnNew(true), UserConversationSyncPointDoc.class);
        }
    }

    private UserConversationSyncPoint toDomain(UserConversationSyncPointDoc doc) {
        UserConversationSyncPoint syncPoint = new UserConversationSyncPoint();
        syncPoint.setId(doc.getId());
        syncPoint.setUserId(doc.getUserId());
        syncPoint.setConversationId(doc.getConversationId());
        syncPoint.setReadSeq(doc.getReadSeq());
        syncPoint.setMaxSeq(doc.getMaxSeq());
        syncPoint.setMinSeq(doc.getMinSeq());
        syncPoint.setDeletedSeq(doc.getDeletedSeq());
        return syncPoint;
    }

    private static List<String> dedupeConversationIds(List<String> conversationIds) {
        return conversationIds.stream()
                .filter(Objects::nonNull)
                .filter(conversationId -> !conversationId.isBlank())
                .collect(Collectors.collectingAndThen(
                        Collectors.toCollection(LinkedHashSet::new),
                        ArrayList::new
                ));
    }

    private static String docId(String userId, String conversationId) {
        return userId + ":" + conversationId;
    }
}
