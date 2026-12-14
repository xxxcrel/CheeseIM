package com.cheeseocean.im.storage.mongo.business.impl;

import com.cheeseocean.im.common.api.business.domain.ConversationVersionLog;
import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.storage.mongo.business.document.conversation.ConversationVersionLogDoc;
import com.cheeseocean.im.storage.mongo.business.document.conversation.ConversationVersionCursorDoc;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * {@link ConversationVersionLogRepository} 的 MongoDB 实现。
 *
 * @author xxxcrel
 */
@Repository
public class ConversationVersionLogRepositoryImpl implements ConversationVersionLogRepository {

    private final MongoTemplate mongoTemplate;

    public ConversationVersionLogRepositoryImpl(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
    }

    @Override
    public ConversationVersionLog append(String ownerUserId, String conversationId, ConversationVersionOperation operation) {
        return appendInternal(ownerUserId, conversationId, operation, null);
    }

    @Override
    public void appendBatch(
            List<String> ownerUserIds,
            String conversationId,
            ConversationVersionOperation operation) {
        if (ownerUserIds == null || ownerUserIds.isEmpty() || isBlank(conversationId) || operation == null) {
            return;
        }
        List<String> validOwners = ownerUserIds.stream()
                .filter(id -> !isBlank(id))
                .distinct()
                .toList();
        if (validOwners.isEmpty()) {
            return;
        }
        if (validOwners.size() == 1) {
            appendInternal(validOwners.get(0), conversationId, operation, null);
            return;
        }
        Instant now = Instant.now();
        List<ConversationVersionCursorDoc> existingCursors = mongoTemplate.find(
                Query.query(Criteria.where("_id").in(validOwners)),
                ConversationVersionCursorDoc.class);
        Set<String> existingIds = new HashSet<>(existingCursors.size());
        for (ConversationVersionCursorDoc doc : existingCursors) {
            if (doc != null && !isBlank(doc.getOwnerUserId())) {
                existingIds.add(doc.getOwnerUserId());
            }
        }
        List<String> missingOwners = new ArrayList<>();
        for (String ownerId : validOwners) {
            if (!existingIds.contains(ownerId)) {
                missingOwners.add(ownerId);
            }
        }
        if (!missingOwners.isEmpty()) {
            BulkOperations initBulk = mongoTemplate.bulkOps(
                    BulkOperations.BulkMode.UNORDERED, ConversationVersionCursorDoc.class);
            for (String ownerId : missingOwners) {
                initBulk.upsert(
                        Query.query(Criteria.where("_id").is(ownerId)),
                        new Update()
                                .setOnInsert("_id", ownerId)
                                .setOnInsert("versionId", UUID.randomUUID().toString())
                                .setOnInsert("version", 0L)
                                .setOnInsert("updatedAt", now));
            }
            initBulk.execute();
        }
        BulkOperations incBulk = mongoTemplate.bulkOps(
                BulkOperations.BulkMode.UNORDERED, ConversationVersionCursorDoc.class);
        for (String ownerId : validOwners) {
            incBulk.updateOne(
                    Query.query(Criteria.where("_id").is(ownerId)),
                    new Update().inc("version", 1L).set("updatedAt", now));
        }
        incBulk.execute();
        List<ConversationVersionCursorDoc> updatedCursors = mongoTemplate.find(
                Query.query(Criteria.where("_id").in(validOwners)),
                ConversationVersionCursorDoc.class);
        Map<String, ConversationVersionCursorDoc> cursorByOwner = new HashMap<>(updatedCursors.size());
        for (ConversationVersionCursorDoc doc : updatedCursors) {
            if (doc != null && !isBlank(doc.getOwnerUserId())) {
                cursorByOwner.put(doc.getOwnerUserId(), doc);
            }
        }
        List<ConversationVersionLogDoc> logs = new ArrayList<>(validOwners.size());
        for (String ownerId : validOwners) {
            ConversationVersionCursorDoc cursor = cursorByOwner.get(ownerId);
            if (cursor == null || cursor.getVersion() == null || isBlank(cursor.getVersionId())) {
                continue;
            }
            ConversationVersionLogDoc doc = new ConversationVersionLogDoc();
            doc.setId(ownerId + ":" + cursor.getVersionId() + ":" + cursor.getVersion());
            doc.setOwnerUserId(ownerId);
            doc.setConversationId(conversationId);
            doc.setVersionId(cursor.getVersionId());
            doc.setVersion(cursor.getVersion());
            doc.setOperation(operation);
            doc.setCreatedAt(now);
            logs.add(doc);
        }
        if (!logs.isEmpty()) {
            BulkOperations logBulk = mongoTemplate.bulkOps(
                    BulkOperations.BulkMode.UNORDERED, ConversationVersionLogDoc.class);
            for (ConversationVersionLogDoc logDoc : logs) {
                logBulk.upsert(
                        Query.query(Criteria.where("_id").is(logDoc.getId())
                                .and("ownerUserId").is(logDoc.getOwnerUserId())
                                .and("versionId").is(logDoc.getVersionId())),
                        new Update()
                                .setOnInsert("ownerUserId", logDoc.getOwnerUserId())
                                .setOnInsert("conversationId", logDoc.getConversationId())
                                .setOnInsert("versionId", logDoc.getVersionId())
                                .setOnInsert("version", logDoc.getVersion())
                                .setOnInsert("operation", logDoc.getOperation())
                                .setOnInsert("createdAt", logDoc.getCreatedAt()));
            }
            logBulk.execute();
        }
    }

    @Override
    public ConversationVersionLog appendIdempotent(
            String ownerUserId,
            String conversationId,
            ConversationVersionOperation operation,
            String idempotencyKey) {
        if (isBlank(ownerUserId) || isBlank(conversationId) || operation == null) {
            return null;
        }
        if (isBlank(idempotencyKey)) {
            return appendInternal(ownerUserId, conversationId, operation, null);
        }
        Optional<ConversationVersionLog> existing = findByIdempotencyKey(ownerUserId, idempotencyKey);
        if (existing.isPresent()) {
            return existing.get();
        }
        return appendInternal(ownerUserId, conversationId, operation, idempotencyKey);
    }

    private ConversationVersionLog appendInternal(
            String ownerUserId,
            String conversationId,
            ConversationVersionOperation operation,
            String idempotencyKey) {
        if (isBlank(ownerUserId) || isBlank(conversationId) || operation == null) {
            return null;
        }
        Instant now = Instant.now();
        // 热路径直接原子递增已有 cursor，消除常态下多余的 findById RTT；仅在首次缺失时回退初始化。
        ConversationVersionCursorDoc cursor = mongoTemplate.findAndModify(
                Query.query(Criteria.where("_id").is(ownerUserId)),
                new Update()
                        .inc("version", 1L)
                        .set("updatedAt", now),
                FindAndModifyOptions.options().returnNew(true),
                ConversationVersionCursorDoc.class);
        if (cursor == null) {
            ensureVersionCursor(ownerUserId);
            cursor = mongoTemplate.findAndModify(
                    Query.query(Criteria.where("_id").is(ownerUserId)),
                    new Update()
                            .inc("version", 1L)
                            .set("updatedAt", now),
                    FindAndModifyOptions.options().returnNew(true),
                    ConversationVersionCursorDoc.class);
        }
        if (cursor == null || cursor.getVersion() == null || isBlank(cursor.getVersionId())) {
            throw new IllegalStateException("Conversation version cursor allocation failed");
        }
        String versionId = cursor.getVersionId();
        long nextVersion = cursor.getVersion();

        ConversationVersionLogDoc doc = new ConversationVersionLogDoc();
        doc.setId(ownerUserId + ":" + versionId + ":" + nextVersion);
        doc.setOwnerUserId(ownerUserId);
        doc.setConversationId(conversationId);
        doc.setVersionId(versionId);
        doc.setVersion(nextVersion);
        doc.setOperation(operation);
        if (!isBlank(idempotencyKey)) {
            doc.setIdempotencyKey(idempotencyKey);
        }
        doc.setCreatedAt(now);
        try {
            mongoTemplate.insert(doc);
            return toDomain(doc);
        } catch (DuplicateKeyException ex) {
            if (!isBlank(idempotencyKey)) {
                Optional<ConversationVersionLog> winner = findByIdempotencyKey(ownerUserId, idempotencyKey);
                if (winner.isPresent()) {
                    return winner.get();
                }
            }
            throw ex;
        }
    }

    private void ensureVersionCursor(String ownerUserId) {
        if (mongoTemplate.findById(ownerUserId, ConversationVersionCursorDoc.class) != null) {
            return;
        }
        Optional<ConversationVersionLog> latest = findLegacyLatest(ownerUserId);
        String versionId = latest.map(ConversationVersionLog::getVersionId)
                .filter(value -> !value.isBlank())
                .orElseGet(() -> UUID.randomUUID().toString());
        long version = latest.map(ConversationVersionLog::getVersion).orElse(0L);
        Instant updatedAt = latest.map(ConversationVersionLog::getCreatedAt)
                .filter(ts -> ts > 0L)
                .map(Instant::ofEpochMilli)
                .orElseGet(Instant::now);
        // setOnInsert 配合捕获并发 E11000，使首次初始化只保留一个单调锚点并兼容升级前已有版本日志。
        try {
            mongoTemplate.upsert(
                    Query.query(Criteria.where("_id").is(ownerUserId)),
                    new Update()
                            .setOnInsert("versionId", versionId)
                            .setOnInsert("version", version)
                            .setOnInsert("updatedAt", updatedAt),
                    ConversationVersionCursorDoc.class);
        } catch (DuplicateKeyException ignored) {
            // 并发首次初始化已由另一写者完成。
        }
    }

    @Override
    public Optional<ConversationVersionAnchor> findAnchor(String ownerUserId) {
        if (isBlank(ownerUserId)) {
            return Optional.empty();
        }
        ConversationVersionCursorDoc cursor = mongoTemplate.findById(ownerUserId, ConversationVersionCursorDoc.class);
        if (cursor != null && !isBlank(cursor.getVersionId())) {
            long version = cursor.getVersion() == null ? 0L : cursor.getVersion();
            long updatedAtMillis = cursor.getUpdatedAt() == null ? 0L : cursor.getUpdatedAt().toEpochMilli();
            return Optional.of(new ConversationVersionAnchor(ownerUserId, cursor.getVersionId(), version, updatedAtMillis));
        }
        return findLegacyLatest(ownerUserId).map(log -> new ConversationVersionAnchor(
                log.getOwnerUserId(),
                log.getVersionId(),
                log.getVersion(),
                log.getCreatedAt()));
    }

    @Override
    public Optional<ConversationVersionLog> findLatest(String ownerUserId) {
        if (isBlank(ownerUserId)) {
            return Optional.empty();
        }
        ConversationVersionCursorDoc cursor = mongoTemplate.findById(ownerUserId, ConversationVersionCursorDoc.class);
        if (cursor != null && !isBlank(cursor.getVersionId())) {
            Query scoped = Query.query(Criteria.where("ownerUserId").is(ownerUserId)
                            .and("versionId").is(cursor.getVersionId()))
                    .with(Sort.by(Sort.Direction.DESC, "version"))
                    .limit(1);
            return Optional.ofNullable(mongoTemplate.findOne(scoped, ConversationVersionLogDoc.class))
                    .map(this::toDomain);
        }
        return findLegacyLatest(ownerUserId);
    }

    private Optional<ConversationVersionLog> findLegacyLatest(String ownerUserId) {
        Query query = Query.query(Criteria.where("ownerUserId").is(ownerUserId))
                .with(Sort.by(Sort.Direction.DESC, "version"))
                .limit(1);
        return Optional.ofNullable(mongoTemplate.findOne(query, ConversationVersionLogDoc.class))
                .map(this::toDomain);
    }

    private Optional<ConversationVersionLog> findByIdempotencyKey(String ownerUserId, String idempotencyKey) {
        Query query = Query.query(Criteria.where("ownerUserId").is(ownerUserId)
                .and("idempotencyKey").is(idempotencyKey));
        return Optional.ofNullable(mongoTemplate.findOne(query, ConversationVersionLogDoc.class))
                .map(this::toDomain);
    }

    @Override
    public Optional<ConversationVersionLog> findEarliest(String ownerUserId, String versionId) {
        if (isBlank(ownerUserId) || isBlank(versionId)) {
            return Optional.empty();
        }
        Query query = Query.query(Criteria.where("ownerUserId").is(ownerUserId)
                        .and("versionId").is(versionId))
                .with(Sort.by(Sort.Direction.ASC, "version"))
                .limit(1);
        return Optional.ofNullable(mongoTemplate.findOne(query, ConversationVersionLogDoc.class))
                .map(this::toDomain);
    }

    @Override
    public List<ConversationVersionLog> findAfter(String ownerUserId, String versionId, long version, int limit) {
        if (isBlank(ownerUserId) || isBlank(versionId)) {
            return new ArrayList<>();
        }
        int effectiveLimit = limit <= 0 ? 200 : limit;
        Query query = Query.query(Criteria.where("ownerUserId").is(ownerUserId)
                        .and("versionId").is(versionId)
                        .and("version").gt(version))
                .with(Sort.by(Sort.Direction.ASC, "version"))
                .limit(effectiveLimit);
        return mongoTemplate.find(query, ConversationVersionLogDoc.class).stream()
                .map(this::toDomain)
                .collect(Collectors.toCollection(ArrayList::new));
    }

    private ConversationVersionLog toDomain(ConversationVersionLogDoc doc) {
        ConversationVersionLog log = new ConversationVersionLog();
        log.setId(doc.getId());
        log.setOwnerUserId(doc.getOwnerUserId());
        log.setVersionId(doc.getVersionId());
        log.setVersion(doc.getVersion());
        log.setConversationId(doc.getConversationId());
        log.setOperation(doc.getOperation());
        log.setCreatedAt(doc.getCreatedAt() == null ? 0L : doc.getCreatedAt().toEpochMilli());
        return log;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
