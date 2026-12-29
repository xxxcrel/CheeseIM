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
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * {@link ConversationVersionLogRepository} 的 MongoDB 实现。
 *
 * <p>批量追加通过按 {@code ownerUserId} 升序执行单文档原子 {@code findAndModify($inc, returnNew=true)}
 * 申请互不重叠的版本区间，再一次性批量插入版本日志；彻底消除先 bulk {@code $inc} 后独立 {@code find}
 * 导致的同 owner 并发覆盖与版本空洞。日志完整性依赖外层多文档事务（{@code cluster} 副本集开启）。</p>
 *
 * @author xxxcrel
 */
@Repository
@RequiredArgsConstructor
public class ConversationVersionLogRepositoryImpl implements ConversationVersionLogRepository {

    private final MongoTemplate mongoTemplate;

    @Override
    public ConversationVersionLog append(String ownerUserId, String conversationId, ConversationVersionOperation operation) {
        return appendInternal(ownerUserId, conversationId, operation, null);
    }

    @Override
    public void appendBatch(List<VersionLogEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return;
        }
        Map<String, List<VersionLogEntry>> byOwner = new LinkedHashMap<>();
        Set<String> seenBatchKeys = new HashSet<>();
        Set<String> ownersWithKeys = new LinkedHashSet<>();
        Set<String> batchIdempotencyKeys = new LinkedHashSet<>();
        for (VersionLogEntry entry : entries) {
            if (entry == null
                    || isBlank(entry.ownerUserId())
                    || isBlank(entry.conversationId())
                    || entry.operation() == null) {
                continue;
            }
            String normalizedKey = isBlank(entry.idempotencyKey()) ? null : entry.idempotencyKey();
            if (normalizedKey != null
                    && !seenBatchKeys.add(ownerIdempotencyPair(entry.ownerUserId(), normalizedKey))) {
                continue;
            }
            VersionLogEntry normalizedEntry = Objects.equals(normalizedKey, entry.idempotencyKey())
                    ? entry
                    : new VersionLogEntry(entry.ownerUserId(), entry.conversationId(), entry.operation(), normalizedKey);
            if (normalizedKey != null) {
                ownersWithKeys.add(entry.ownerUserId());
                batchIdempotencyKeys.add(normalizedKey);
            }
            byOwner.computeIfAbsent(entry.ownerUserId(), ignored -> new ArrayList<>()).add(normalizedEntry);
        }
        if (byOwner.isEmpty()) {
            return;
        }
        if (byOwner.size() == 1) {
            List<VersionLogEntry> singleOwner = byOwner.values().iterator().next();
            if (singleOwner.size() == 1) {
                VersionLogEntry single = singleOwner.get(0);
                appendIdempotent(
                        single.ownerUserId(),
                        single.conversationId(),
                        single.operation(),
                        single.idempotencyKey());
                return;
            }
        }
        Set<String> existingPairs = new HashSet<>();
        if (!batchIdempotencyKeys.isEmpty()) {
            Query existingQuery = Query.query(Criteria.where("ownerUserId").in(ownersWithKeys)
                    .and("idempotencyKey").in(batchIdempotencyKeys));
            existingQuery.fields().include("ownerUserId").include("idempotencyKey");
            for (ConversationVersionLogDoc existingDoc :
                    mongoTemplate.find(existingQuery, ConversationVersionLogDoc.class)) {
                if (!isBlank(existingDoc.getOwnerUserId()) && !isBlank(existingDoc.getIdempotencyKey())) {
                    existingPairs.add(ownerIdempotencyPair(
                            existingDoc.getOwnerUserId(), existingDoc.getIdempotencyKey()));
                }
            }
        }
        List<String> sortedOwners = new ArrayList<>(byOwner.keySet());
        sortedOwners.sort(String::compareTo);
        Instant now = Instant.now();
        List<ConversationVersionLogDoc> logs = new ArrayList<>(entries.size());
        List<VersionLogEntry> pendingEntries = new ArrayList<>(entries.size());
        boolean allHaveIdempotencyKey = true;
        for (String ownerId : sortedOwners) {
            List<VersionLogEntry> ownerEntries = byOwner.get(ownerId);
            List<VersionLogEntry> newEntries = existingPairs.isEmpty()
                    ? ownerEntries
                    : filterNewEntries(ownerId, ownerEntries, existingPairs);
            if (newEntries.isEmpty()) {
                continue;
            }
            ConversationVersionCursorDoc cursor = allocateVersionRange(ownerId, newEntries.size(), now);
            long endVersion = cursor.getVersion();
            long startVersion = endVersion - newEntries.size() + 1L;
            for (int i = 0; i < newEntries.size(); i++) {
                VersionLogEntry item = newEntries.get(i);
                long version = startVersion + i;
                ConversationVersionLogDoc doc = new ConversationVersionLogDoc();
                doc.setId(ownerId + ":" + cursor.getVersionId() + ":" + version);
                doc.setOwnerUserId(ownerId);
                doc.setConversationId(item.conversationId());
                doc.setVersionId(cursor.getVersionId());
                doc.setVersion(version);
                doc.setOperation(item.operation());
                if (item.idempotencyKey() != null) {
                    doc.setIdempotencyKey(item.idempotencyKey());
                } else {
                    allHaveIdempotencyKey = false;
                }
                doc.setCreatedAt(now);
                logs.add(doc);
                pendingEntries.add(item);
            }
        }
        if (!logs.isEmpty()) {
            BulkOperations logBulk = mongoTemplate.bulkOps(
                    BulkOperations.BulkMode.ORDERED, ConversationVersionLogDoc.class);
            for (ConversationVersionLogDoc logDoc : logs) {
                logBulk.insert(logDoc);
            }
            try {
                logBulk.execute();
            } catch (DuplicateKeyException ex) {
                // 仅当批内全部具备幂等键时逐条幂等回查收敛，避免无幂等键条目在部分插入后重放重复记录。
                if (!allHaveIdempotencyKey) {
                    throw ex;
                }
                for (VersionLogEntry entry : pendingEntries) {
                    appendIdempotent(
                            entry.ownerUserId(),
                            entry.conversationId(),
                            entry.operation(),
                            entry.idempotencyKey());
                }
            }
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
        ConversationVersionCursorDoc cursor = allocateVersionRange(ownerUserId, 1L, now);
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

    private ConversationVersionCursorDoc allocateVersionRange(String ownerUserId, long delta, Instant now) {
        // 热路径单次原子 findAndModify 递增区间，仅首次缺失时初始化游标后再原子申请，确保并发区间互不重叠。
        ConversationVersionCursorDoc cursor = mongoTemplate.findAndModify(
                Query.query(Criteria.where("_id").is(ownerUserId)),
                new Update()
                        .inc("version", delta)
                        .set("updatedAt", now),
                FindAndModifyOptions.options().returnNew(true),
                ConversationVersionCursorDoc.class);
        if (cursor == null) {
            ensureVersionCursor(ownerUserId);
            cursor = mongoTemplate.findAndModify(
                    Query.query(Criteria.where("_id").is(ownerUserId)),
                    new Update()
                            .inc("version", delta)
                            .set("updatedAt", now),
                    FindAndModifyOptions.options().returnNew(true),
                    ConversationVersionCursorDoc.class);
        }
        if (cursor == null || cursor.getVersion() == null || isBlank(cursor.getVersionId())) {
            throw new IllegalStateException("Conversation version cursor allocation failed: " + ownerUserId);
        }
        return cursor;
    }

    private void ensureVersionCursor(String ownerUserId) {
        if (mongoTemplate.findById(ownerUserId, ConversationVersionCursorDoc.class) != null) {
            return;
        }
        // setOnInsert 配合捕获并发 E11000，使首次初始化只保留一个单调锚点。
        try {
            mongoTemplate.upsert(
                    Query.query(Criteria.where("_id").is(ownerUserId)),
                    new Update()
                            .setOnInsert("versionId", UUID.randomUUID().toString())
                            .setOnInsert("version", 0L)
                            .setOnInsert("updatedAt", Instant.now()),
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
        if (cursor == null || isBlank(cursor.getVersionId())) {
            return Optional.empty();
        }
        long version = cursor.getVersion() == null ? 0L : cursor.getVersion();
        long updatedAtMillis = cursor.getUpdatedAt() == null ? 0L : cursor.getUpdatedAt().toEpochMilli();
        return Optional.of(new ConversationVersionAnchor(ownerUserId, cursor.getVersionId(), version, updatedAtMillis));
    }

    @Override
    public Optional<ConversationVersionLog> findLatest(String ownerUserId) {
        if (isBlank(ownerUserId)) {
            return Optional.empty();
        }
        ConversationVersionCursorDoc cursor = mongoTemplate.findById(ownerUserId, ConversationVersionCursorDoc.class);
        if (cursor == null || isBlank(cursor.getVersionId())) {
            return Optional.empty();
        }
        Query scoped = Query.query(Criteria.where("ownerUserId").is(ownerUserId)
                        .and("versionId").is(cursor.getVersionId()))
                .with(Sort.by(Sort.Direction.DESC, "version"))
                .limit(1);
        return Optional.ofNullable(mongoTemplate.findOne(scoped, ConversationVersionLogDoc.class))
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

    private static List<VersionLogEntry> filterNewEntries(
            String ownerId,
            List<VersionLogEntry> ownerEntries,
            Set<String> existingPairs) {
        List<VersionLogEntry> newEntries = new ArrayList<>(ownerEntries.size());
        for (VersionLogEntry item : ownerEntries) {
            if (item.idempotencyKey() == null
                    || !existingPairs.contains(ownerIdempotencyPair(ownerId, item.idempotencyKey()))) {
                newEntries.add(item);
            }
        }
        return newEntries;
    }

    private static String ownerIdempotencyPair(String ownerUserId, String idempotencyKey) {
        return ownerUserId + '\0' + idempotencyKey;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
