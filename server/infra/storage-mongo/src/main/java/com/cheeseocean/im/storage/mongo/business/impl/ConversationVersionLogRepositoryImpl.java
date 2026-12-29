package com.cheeseocean.im.storage.mongo.business.impl;

import com.cheeseocean.im.common.api.business.domain.ConversationVersionLog;
import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.business.transaction.PersistenceTransactionExecutor;
import com.cheeseocean.im.storage.mongo.business.document.conversation.ConversationVersionCursorDoc;
import com.cheeseocean.im.storage.mongo.business.document.conversation.ConversationVersionLogDoc;
import com.mongodb.ClientBulkWriteException;
import com.mongodb.ErrorCategory;
import com.mongodb.MongoBulkWriteException;
import com.mongodb.bulk.BulkWriteError;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.BulkOperationException;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.MongoDatabaseUtils;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * {@link ConversationVersionLogRepository} 的 MongoDB 实现。
 *
 * <p>副本集事务内查询幂等键、按 owner 升序递增游标并插入版本日志。
 * 非事务模式仅保证每个游标分配的区间不重叠，写入失败时可能保留版本空洞或部分日志。</p>
 *
 * @author xxxcrel
 */
@Repository
@RequiredArgsConstructor
public class ConversationVersionLogRepositoryImpl implements ConversationVersionLogRepository {

    private final MongoTemplate mongoTemplate;
    private final PersistenceTransactionExecutor transactionExecutor;

    @Override
    public ConversationVersionLog append(String ownerUserId, String conversationId, ConversationVersionOperation operation) {
        return appendIdempotent(ownerUserId, conversationId, operation, null);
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
        boolean allKeyed = true;
        for (VersionLogEntry entry : entries) {
            if (entry == null
                    || isBlank(entry.ownerUserId())
                    || isBlank(entry.conversationId())
                    || entry.operation() == null) {
                continue;
            }
            String key = entry.idempotencyKey();
            if (key == null) {
                allKeyed = false;
            } else {
                if (!seenBatchKeys.add(ownerIdempotencyPair(entry.ownerUserId(), key))) {
                    continue;
                }
                ownersWithKeys.add(entry.ownerUserId());
                batchIdempotencyKeys.add(key);
            }
            byOwner.computeIfAbsent(entry.ownerUserId(), ignored -> new ArrayList<>()).add(entry);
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
        if (hasActiveMongoTransaction()) {
            appendBatchOnce(byOwner, ownersWithKeys, batchIdempotencyKeys, true);
            return;
        }
        boolean transactional = transactionExecutor.isTransactionsEnabled();
        Supplier<Boolean> write = () -> {
            appendBatchOnce(byOwner, ownersWithKeys, batchIdempotencyKeys, transactional);
            return true;
        };
        try {
            executeWrite(transactional, allKeyed, write);
        } catch (BulkOperationException | DuplicateKeyException exception) {
            if (!allKeyed || !isOnlyDuplicateKey(exception)) {
                throw exception;
            }
            if (transactional) {
                // 首次事务已回滚，重新查重后只给仍缺失的日志分配版本。
                executeWrite(true, true, write);
                return;
            }
            // 单节点有序批插可能已提交前缀，仅逐条按幂等键恢复。
            for (List<VersionLogEntry> ownerEntries : byOwner.values()) {
                for (VersionLogEntry entry : ownerEntries) {
                    appendIdempotent(
                            entry.ownerUserId(), entry.conversationId(), entry.operation(), entry.idempotencyKey());
                }
            }
        }
    }

    private void appendBatchOnce(
            Map<String, List<VersionLogEntry>> byOwner,
            Set<String> ownersWithKeys,
            Set<String> batchIdempotencyKeys,
            boolean transactional) {
        Set<String> existingPairs = findExistingPairs(ownersWithKeys, batchIdempotencyKeys);
        List<String> sortedOwners = new ArrayList<>(byOwner.keySet());
        sortedOwners.sort(String::compareTo);
        Instant now = Instant.now();
        List<ConversationVersionLogDoc> logs = new ArrayList<>();
        for (String ownerId : sortedOwners) {
            List<VersionLogEntry> ownerEntries = byOwner.get(ownerId);
            List<VersionLogEntry> newEntries = existingPairs.isEmpty()
                    ? ownerEntries
                    : filterNewEntries(ownerId, ownerEntries, existingPairs);
            if (newEntries.isEmpty()) {
                continue;
            }
            ConversationVersionCursorDoc cursor = allocateVersionRange(ownerId, newEntries.size(), now, transactional);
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
                }
                doc.setCreatedAt(now);
                logs.add(doc);
            }
        }
        if (!logs.isEmpty()) {
            BulkOperations logBulk = mongoTemplate.bulkOps(
                    BulkOperations.BulkMode.ORDERED, ConversationVersionLogDoc.class);
            for (ConversationVersionLogDoc logDoc : logs) {
                logBulk.insert(logDoc);
            }
            logBulk.execute();
        }
    }

    private Set<String> findExistingPairs(Set<String> ownersWithKeys, Set<String> batchIdempotencyKeys) {
        if (batchIdempotencyKeys.isEmpty()) {
            return Set.of();
        }
        Query existingQuery = Query.query(Criteria.where("ownerUserId").in(ownersWithKeys)
                .and("idempotencyKey").in(batchIdempotencyKeys));
        existingQuery.fields().include("ownerUserId").include("idempotencyKey");
        Set<String> existingPairs = new HashSet<>();
        for (ConversationVersionLogDoc existingDoc : mongoTemplate.find(existingQuery, ConversationVersionLogDoc.class)) {
            if (!isBlank(existingDoc.getOwnerUserId()) && !isBlank(existingDoc.getIdempotencyKey())) {
                existingPairs.add(ownerIdempotencyPair(existingDoc.getOwnerUserId(), existingDoc.getIdempotencyKey()));
            }
        }
        return existingPairs;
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
        String key = isBlank(idempotencyKey) ? null : idempotencyKey;
        if (hasActiveMongoTransaction()) {
            return appendSingle(ownerUserId, conversationId, operation, key, true);
        }
        boolean transactional = transactionExecutor.isTransactionsEnabled();
        try {
            return executeWrite(transactional, key != null,
                    () -> appendSingle(ownerUserId, conversationId, operation, key, transactional));
        } catch (DuplicateKeyException exception) {
            if (key == null || !isOnlyDuplicateKey(exception)) {
                throw exception;
            }
            return findByIdempotencyKey(ownerUserId, key).orElseThrow(() -> exception);
        }
    }

    private ConversationVersionLog appendSingle(
            String ownerUserId,
            String conversationId,
            ConversationVersionOperation operation,
            String idempotencyKey,
            boolean transactional) {
        if (idempotencyKey != null) {
            Optional<ConversationVersionLog> existing = findByIdempotencyKey(ownerUserId, idempotencyKey);
            if (existing.isPresent()) {
                return existing.get();
            }
        }
        Instant now = Instant.now();
        ConversationVersionCursorDoc cursor = allocateVersionRange(ownerUserId, 1L, now, transactional);
        String versionId = cursor.getVersionId();
        long nextVersion = cursor.getVersion();

        ConversationVersionLogDoc doc = new ConversationVersionLogDoc();
        doc.setId(ownerUserId + ":" + versionId + ":" + nextVersion);
        doc.setOwnerUserId(ownerUserId);
        doc.setConversationId(conversationId);
        doc.setVersionId(versionId);
        doc.setVersion(nextVersion);
        doc.setOperation(operation);
        if (idempotencyKey != null) {
            doc.setIdempotencyKey(idempotencyKey);
        }
        doc.setCreatedAt(now);
        mongoTemplate.insert(doc);
        return toDomain(doc);
    }

    private boolean hasActiveMongoTransaction() {
        MongoDatabaseFactory factory = mongoTemplate.getMongoDatabaseFactory();
        return factory != null && MongoDatabaseUtils.isTransactionActive(factory);
    }

    private <T> T executeWrite(boolean transactional, boolean replayableAfterCommitAttempt, Supplier<T> write) {
        if (!transactional) {
            return write.get();
        }
        AtomicReference<T> result = new AtomicReference<>();
        transactionExecutor.execute(() -> {
            if (!replayableAfterCommitAttempt && result.get() != null) {
                // 事务体已执行完成，提交结果未知时无幂等键写入无法安全重试。
                throw new IllegalStateException("Cannot retry conversation version log write after an uncertain commit");
            }
            result.set(write.get());
        });
        return result.get();
    }

    private static boolean isOnlyDuplicateKey(RuntimeException exception) {
        Throwable cause = exception.getCause();
        if (cause instanceof MongoBulkWriteException bulkFailure) {
            return bulkFailure.getWriteConcernError() == null && duplicateErrors(bulkFailure.getWriteErrors());
        }
        if (cause instanceof ClientBulkWriteException bulkFailure
                && (!bulkFailure.getWriteConcernErrors().isEmpty() || bulkFailure.getCause() != null)) {
            return false;
        }
        if (exception instanceof BulkOperationException bulkFailure) {
            return duplicateErrors(bulkFailure.getErrors());
        }
        return exception instanceof DuplicateKeyException;
    }

    private static boolean duplicateErrors(List<BulkWriteError> errors) {
        return !errors.isEmpty() && errors.stream()
                .allMatch(error -> ErrorCategory.fromErrorCode(error.getCode()) == ErrorCategory.DUPLICATE_KEY);
    }

    private ConversationVersionCursorDoc allocateVersionRange(
            String ownerUserId, long delta, Instant now, boolean transactional) {
        // 热路径单次原子 findAndModify 递增区间，仅首次缺失时初始化游标后再原子申请，确保并发区间互不重叠。
        ConversationVersionCursorDoc cursor = mongoTemplate.findAndModify(
                Query.query(Criteria.where("_id").is(ownerUserId)),
                new Update()
                        .inc("version", delta)
                        .set("updatedAt", now),
                FindAndModifyOptions.options().returnNew(true),
                ConversationVersionCursorDoc.class);
        if (cursor == null) {
            ensureVersionCursor(ownerUserId, transactional);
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

    private void ensureVersionCursor(String ownerUserId, boolean transactional) {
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
        } catch (DuplicateKeyException exception) {
            if (transactional) {
                throw exception;
            }
            // 单节点并发初始化由另一写者完成，后续查询重用其游标。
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
