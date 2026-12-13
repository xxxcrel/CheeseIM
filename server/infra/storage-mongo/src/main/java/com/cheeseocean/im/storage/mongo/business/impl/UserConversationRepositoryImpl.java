package com.cheeseocean.im.storage.mongo.business.impl;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.storage.mongo.business.document.conversation.UserConversationDoc;
import com.cheeseocean.im.common.core.business.repository.RepositoryLimits;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.BulkOperationException;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.util.ArrayList;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * {@link UserConversationRepository} 的 MongoDB 实现。
 *
 * @author xxxcrel
 */
public class UserConversationRepositoryImpl implements UserConversationRepository {

    private final MongoTemplate mongoTemplate;

    public UserConversationRepositoryImpl(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
    }

    @Override
    public void createIfAbsent(UserConversation conversation) {
        // 只在首次建会话时写入默认状态，避免覆盖用户后续的个性化配置。
        String id = docId(conversation.getOwnerUserId(), conversation.getConversationId());
        Instant now = now(conversation.getCreatedAt(), conversation.getUpdatedAt());
        Query query = identity(
                conversation.getOwnerUserId(), conversation.getConversationId());
        Update update = new Update()
                .setOnInsert("_id", id)
                .setOnInsert("ownerUserId", conversation.getOwnerUserId())
                .setOnInsert("conversationId", conversation.getConversationId())
                .setOnInsert("conversationType", conversation.getChatType())
                .setOnInsert("targetId", conversation.getTargetId())
                .setOnInsert("receiveOpt", conversation.getReceiveOpt())
                .setOnInsert("unreadCount", conversation.getUnreadCount())
                .setOnInsert("pinned", conversation.isPinned())
                .setOnInsert("attachedInfo", conversation.getAttachedInfo())
                .setOnInsert("groupAtType", conversation.getGroupAtType())
                .setOnInsert("autoCleanup", conversation.isAutoCleanup())
                .setOnInsert("autoCleanupCycle", conversation.getCleanupCycle())
                .setOnInsert("latestCleanupTime", conversation.getLatestCleanupTime())
                .setOnInsert("createdAt", now)
                .setOnInsert("updatedAt", now);
        mongoTemplate.upsert(query, update, UserConversationDoc.class);
    }

    @Override
    public void createIfAbsentBatch(List<UserConversation> conversations) {
        if (conversations == null || conversations.isEmpty()) {
            return;
        }
        BulkOperations bulkOps = mongoTemplate.bulkOps(BulkOperations.BulkMode.UNORDERED, UserConversationDoc.class);
        int accepted = 0;
        for (UserConversation conversation : conversations) {
            if (conversation == null
                    || isBlank(conversation.getOwnerUserId())
                    || isBlank(conversation.getConversationId())) {
                continue;
            }
            String id = docId(conversation.getOwnerUserId(), conversation.getConversationId());
            Instant now = now(conversation.getCreatedAt(), conversation.getUpdatedAt());
            Update update = new Update()
                    .setOnInsert("_id", id)
                    .setOnInsert("ownerUserId", conversation.getOwnerUserId())
                    .setOnInsert("conversationId", conversation.getConversationId())
                    .setOnInsert("conversationType", conversation.getChatType())
                    .setOnInsert("targetId", conversation.getTargetId())
                    .setOnInsert("receiveOpt", conversation.getReceiveOpt())
                    .setOnInsert("unreadCount", conversation.getUnreadCount())
                    .setOnInsert("pinned", conversation.isPinned())
                    .setOnInsert("attachedInfo", conversation.getAttachedInfo())
                    .setOnInsert("groupAtType", conversation.getGroupAtType())
                    .setOnInsert("autoCleanup", conversation.isAutoCleanup())
                    .setOnInsert("autoCleanupCycle", conversation.getCleanupCycle())
                    .setOnInsert("latestCleanupTime", conversation.getLatestCleanupTime())
                    .setOnInsert("createdAt", now)
                    .setOnInsert("updatedAt", now);
            bulkOps.upsert(identity(conversation.getOwnerUserId(), conversation.getConversationId()), update);
            accepted++;
        }
        if (accepted == 0) {
            return;
        }
        try {
            bulkOps.execute();
        } catch (BulkOperationException ex) {
            if (!isAllDuplicateKeyErrors(ex)) {
                throw ex;
            }
        }
    }

    @Override
    public void saveAll(List<UserConversation> conversations) {
        if (conversations == null || conversations.isEmpty()) {
            return;
        }
        // 用无序批量 upsert 保持批量写入的幂等性，仅忽略重复键冲突（11000），非冲突异常向上抛出。
        BulkOperations bulkOps = mongoTemplate.bulkOps(BulkOperations.BulkMode.UNORDERED, UserConversationDoc.class);
        int accepted = 0;
        for (UserConversation conversation : conversations) {
            if (conversation == null
                    || isBlank(conversation.getOwnerUserId())
                    || isBlank(conversation.getConversationId())) {
                continue;
            }
            bulkOps.upsert(
                    identity(conversation.getOwnerUserId(), conversation.getConversationId()),
                    toUpsert(conversation)
            );
            accepted++;
        }
        if (accepted == 0) {
            return;
        }
        try {
            bulkOps.execute();
        } catch (BulkOperationException ex) {
            if (!isAllDuplicateKeyErrors(ex)) {
                throw ex;
            }
        }
    }

    private static boolean isAllDuplicateKeyErrors(BulkOperationException ex) {
        return ex.getErrors() != null
                && !ex.getErrors().isEmpty()
                && ex.getErrors().stream().allMatch(err -> err != null && err.getCode() == 11000);
    }

    @Override
    public void updateFields(String ownerUserId, String conversationId, Map<String, Object> fields) {
        if (isBlank(ownerUserId) || isBlank(conversationId) || fields == null || fields.isEmpty()) {
            return;
        }
        Query query = identity(ownerUserId, conversationId);
        Update update = new Update();
        fields.forEach((key, value) -> {
            if (key != null) {
                update.set(key, value);
            }
        });
        update.set("updatedAt", Instant.now());
        mongoTemplate.updateFirst(query, update, UserConversationDoc.class);
    }

    @Override
    public void updateBatchFields(List<String> ownerUserIds, String conversationId, Map<String, Object> fields) {
        if (ownerUserIds == null || ownerUserIds.isEmpty() || isBlank(conversationId) || fields == null || fields.isEmpty()) {
            return;
        }
        List<String> docIds = ownerUserIds.stream()
                .filter(Objects::nonNull)
                .filter(ownerUserId -> !ownerUserId.isBlank())
                .map(ownerUserId -> docId(ownerUserId, conversationId))
                .collect(Collectors.toCollection(ArrayList::new));
        if (docIds.isEmpty()) {
            return;
        }
        List<String> normalizedOwnerUserIds = ownerUserIds.stream()
                .filter(Objects::nonNull)
                .filter(ownerUserId -> !ownerUserId.isBlank())
                .distinct()
                .toList();
        Query query = Query.query(Criteria.where("_id").in(docIds)
                .and("ownerUserId").in(normalizedOwnerUserIds)
                .and("conversationId").is(conversationId));
        Update update = new Update();
        fields.forEach((key, value) -> {
            if (key != null) {
                update.set(key, value);
            }
        });
        update.set("updatedAt", Instant.now());
        mongoTemplate.updateMulti(query, update, UserConversationDoc.class);
    }

    @Override
    public void resetUnreadCountBatch(List<ConversationKey> keys) {
        if (keys == null || keys.isEmpty()) {
            return;
        }
        BulkOperations bulkOps = mongoTemplate.bulkOps(BulkOperations.BulkMode.UNORDERED, UserConversationDoc.class);
        Instant now = Instant.now();
        int accepted = 0;
        for (ConversationKey key : keys) {
            if (key == null || isBlank(key.ownerUserId()) || isBlank(key.conversationId())) {
                continue;
            }
            Update update = new Update()
                    .set("unreadCount", 0)
                    .set("updatedAt", now);
            bulkOps.updateOne(identity(key.ownerUserId(), key.conversationId()), update);
            accepted++;
        }
        if (accepted > 0) {
            bulkOps.execute();
        }
    }

    @Override
    public void delete(String ownerUserId, String conversationId) {
        if (isBlank(ownerUserId) || isBlank(conversationId)) {
            return;
        }
        Query query = identity(ownerUserId, conversationId);
        mongoTemplate.remove(query, UserConversationDoc.class);
    }

    @Override
    public UserConversation findOne(String ownerUserId, String conversationId) {
        Query query = identity(ownerUserId, conversationId);
        UserConversationDoc doc = mongoTemplate.findOne(query, UserConversationDoc.class);
        return doc == null ? null : toDomain(doc);
    }

    /** 全量拉取安全上限，避免极端账号（如客服/机器人）无界装载会话导致内存放大。 */
    static final int MAX_FIND_ALL_LIMIT = RepositoryLimits.MAX_CONVERSATIONS_PER_USER;

    @Override
    public List<UserConversation> findAll(String ownerUserId) {
        Query query = Query.query(Criteria.where("ownerUserId").is(ownerUserId))
                .with(Sort.by(Sort.Direction.DESC, "updatedAt"))
                .limit(MAX_FIND_ALL_LIMIT);
        return mongoTemplate.find(query, UserConversationDoc.class).stream()
                .map(this::toDomain)
                .collect(Collectors.toCollection(ArrayList::new));
    }

    @Override
    public List<UserConversation> findByIds(String ownerUserId, List<String> conversationIds) {
        if (isBlank(ownerUserId) || conversationIds == null || conversationIds.isEmpty()) {
            return new ArrayList<>();
        }
        List<String> docIds = conversationIds.stream()
                .filter(Objects::nonNull)
                .filter(conversationId -> !conversationId.isBlank())
                .map(conversationId -> docId(ownerUserId, conversationId))
                .collect(Collectors.toCollection(ArrayList::new));
        if (docIds.isEmpty()) {
            return new ArrayList<>();
        }
        Query query = Query.query(Criteria.where("_id").in(docIds)
                .and("ownerUserId").is(ownerUserId));
        return mongoTemplate.find(query, UserConversationDoc.class).stream()
                .map(this::toDomain)
                .collect(Collectors.toCollection(ArrayList::new));
    }

    @Override
    public List<String> findConversationIds(String ownerUserId) {
        Query query = Query.query(Criteria.where("ownerUserId").is(ownerUserId))
                .with(Sort.by(Sort.Direction.DESC, "updatedAt"))
                .limit(MAX_FIND_ALL_LIMIT);
        query.fields().include("conversationId");
        return mongoTemplate.find(query, UserConversationDoc.class).stream()
                .map(UserConversationDoc::getConversationId)
                .collect(Collectors.toCollection(ArrayList::new));
    }

    @Override
    public List<String> findExistingOwnerUserIds(List<String> ownerUserIds, String conversationId) {
        if (ownerUserIds == null || ownerUserIds.isEmpty() || isBlank(conversationId)) {
            return new ArrayList<>();
        }
        List<String> docIds = ownerUserIds.stream()
                .filter(Objects::nonNull)
                .filter(ownerUserId -> !ownerUserId.isBlank())
                .map(ownerUserId -> docId(ownerUserId, conversationId))
                .collect(Collectors.toCollection(ArrayList::new));
        if (docIds.isEmpty()) {
            return new ArrayList<>();
        }
        Query query = Query.query(Criteria.where("_id").in(docIds)
                .and("ownerUserId").in(ownerUserIds)
                .and("conversationId").is(conversationId));
        query.fields().include("ownerUserId");
        return mongoTemplate.find(query, UserConversationDoc.class).stream()
                .map(UserConversationDoc::getOwnerUserId)
                .collect(Collectors.toCollection(ArrayList::new));
    }

    @Override
    public List<String> findNotNotifyConversationIds(String ownerUserId) {
        Query query = Query.query(
                Criteria.where("ownerUserId").is(ownerUserId).and("receiveOpt").is(2)
        ).with(Sort.by(Sort.Direction.DESC, "updatedAt"));
        query.fields().include("conversationId");
        return mongoTemplate.find(query, UserConversationDoc.class).stream()
                .map(UserConversationDoc::getConversationId)
                .collect(Collectors.toCollection(ArrayList::new));
    }

    @Override
    public List<String> findPinnedConversationIds(String ownerUserId) {
        // 置顶列表仍按最近更新时间排序，便于直接用于客户端展示。
        Query query = Query.query(Criteria.where("ownerUserId").is(ownerUserId).and("pinned").is(true))
                .with(Sort.by(Sort.Direction.DESC, "updatedAt"));
        query.fields().include("conversationId");
        return mongoTemplate.find(query, UserConversationDoc.class).stream()
                .map(UserConversationDoc::getConversationId)
                .collect(Collectors.toCollection(ArrayList::new));
    }

    private Update toUpsert(UserConversation conversation) {
        Instant createdAt = toInstant(conversation.getCreatedAt());
        Instant updatedAt = toInstant(conversation.getUpdatedAt());
        Update update = new Update()
                .set("ownerUserId", conversation.getOwnerUserId())
                .set("conversationId", conversation.getConversationId())
                .set("conversationType", conversation.getChatType())
                .set("targetId", conversation.getTargetId())
                .set("receiveOpt", conversation.getReceiveOpt())
                .set("unreadCount", conversation.getUnreadCount())
                .set("pinned", conversation.isPinned())
                .set("attachedInfo", conversation.getAttachedInfo())
                .set("groupAtType", conversation.getGroupAtType())
                .set("autoCleanup", conversation.isAutoCleanup())
                .set("autoCleanupCycle", conversation.getCleanupCycle())
                .set("latestCleanupTime", conversation.getLatestCleanupTime())
                .set("updatedAt", updatedAt != null ? updatedAt : Instant.now());
        if (createdAt != null) {
            update.setOnInsert("createdAt", createdAt);
        }
        return update;
    }

    private UserConversation toDomain(UserConversationDoc doc) {
        UserConversation conversation = new UserConversation();
        conversation.setOwnerUserId(doc.getOwnerUserId());
        conversation.setConversationId(doc.getConversationId());
        conversation.setChatType(doc.getChatType());
        conversation.setTargetId(doc.getTargetId());
        conversation.setReceiveOpt(doc.getReceiveOpt());
        conversation.setUnreadCount(doc.getUnreadCount());
        conversation.setPinned(doc.isPinned());
        conversation.setAttachedInfo(doc.getAttachedInfo());
        conversation.setGroupAtType(doc.getGroupAtType());
        conversation.setAutoCleanup(doc.isAutoCleanup());
        conversation.setCleanupCycle(doc.getAutoCleanupCycle());
        conversation.setLatestCleanupTime(doc.getLatestCleanupTime());
        conversation.setCreatedAt(doc.getCreatedAt() != null ? doc.getCreatedAt().toEpochMilli() : 0L);
        conversation.setUpdatedAt(doc.getUpdatedAt() != null ? doc.getUpdatedAt().toEpochMilli() : 0L);
        return conversation;
    }

    private static String docId(String ownerUserId, String conversationId) {
        return ownerUserId + ":" + conversationId;
    }

    private static Query identity(String ownerUserId, String conversationId) {
        return Query.query(Criteria.where("_id").is(docId(ownerUserId, conversationId))
                .and("ownerUserId").is(ownerUserId)
                .and("conversationId").is(conversationId));
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static Instant toInstant(long epochMilli) {
        return epochMilli > 0 ? Instant.ofEpochMilli(epochMilli) : null;
    }

    private static Instant now(long createdAt, long updatedAt) {
        Instant updated = toInstant(updatedAt);
        if (updated != null) {
            return updated;
        }
        Instant created = toInstant(createdAt);
        return created != null ? created : Instant.now();
    }
}
