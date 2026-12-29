package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.ConversationVersionLog;
import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImConversationVersionCursorRecord;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImConversationVersionLogRecord;
import org.jooq.BatchBindStep;
import org.jooq.DSLContext;
import org.jooq.Query;
import org.jooq.Record2;
import org.springframework.transaction.support.TransactionTemplate;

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

import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_CONVERSATION_VERSION_CURSOR;
import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_CONVERSATION_VERSION_LOG;

/**
 * {@link ConversationVersionLogRepository} 的 jOOQ 关系型共享实现。
 *
 * <p>版本游标通过直接 {@code UPDATE} 加排他行锁避免 S→X 死锁；幂等检查在锁定游标后以
 * {@code FOR UPDATE} 当前读执行，消除 MySQL {@code REPEATABLE READ} 脏快照导致的版本空洞与幽灵返回。</p>
 *
 * @author xxxcrel
 */
public class JdbcConversationVersionLogRepository implements ConversationVersionLogRepository {

    private static final int DEFAULT_DELETE_BATCH = 500;

    private final DSLContext dsl;
    private final TransactionTemplate transactionTemplate;

    public JdbcConversationVersionLogRepository(DSLContext dsl, TransactionTemplate transactionTemplate) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
    }

    @Override
    public ConversationVersionLog append(
            String ownerUserId,
            String conversationId,
            ConversationVersionOperation operation) {
        return appendIdempotent(ownerUserId, conversationId, operation, null);
    }

    /**
     * 跨会话多用户批量追加版本日志：全局按 {@code owner_user_id} 升序分片并在同一事务内执行。
     *
     * <p>每个分片先按升序幂等初始化缺失游标（避免 MySQL InnoDB 缺行 {@code FOR UPDATE} 间隙锁死锁），
     * 再显式通过 {@code SELECT ... WHERE owner_user_id IN (...) ORDER BY owner_user_id ASC FOR UPDATE}
     * 按确定性升序锁齐并读取当前版本（不依赖 SQL {@code IN} 参数顺序），最后统一单批次更新游标与写入日志。</p>
     */
    @Override
    public void appendBatch(List<VersionLogEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return;
        }
        Map<String, List<VersionLogEntry>> byOwner = new LinkedHashMap<>();
        Set<String> seenBatchKeys = new HashSet<>();
        for (VersionLogEntry entry : entries) {
            if (entry == null
                    || JdbcSqlSupport.isBlank(entry.ownerUserId())
                    || JdbcSqlSupport.isBlank(entry.conversationId())
                    || entry.operation() == null) {
                continue;
            }
            String normalizedKey = JdbcSqlSupport.isBlank(entry.idempotencyKey()) ? null : entry.idempotencyKey();
            if (normalizedKey != null
                    && !seenBatchKeys.add(ownerIdempotencyPair(entry.ownerUserId(), normalizedKey))) {
                continue;
            }
            VersionLogEntry normalizedEntry = Objects.equals(normalizedKey, entry.idempotencyKey())
                    ? entry
                    : new VersionLogEntry(entry.ownerUserId(), entry.conversationId(), entry.operation(), normalizedKey);
            byOwner.computeIfAbsent(entry.ownerUserId(), ignored -> new ArrayList<>()).add(normalizedEntry);
        }
        if (byOwner.isEmpty()) {
            return;
        }
        if (byOwner.size() == 1) {
            List<VersionLogEntry> singleOwnerEntries = byOwner.values().iterator().next();
            if (singleOwnerEntries.size() == 1) {
                VersionLogEntry single = singleOwnerEntries.get(0);
                appendIdempotent(
                        single.ownerUserId(),
                        single.conversationId(),
                        single.operation(),
                        single.idempotencyKey());
                return;
            }
        }
        List<String> sortedOwners = new ArrayList<>(byOwner.keySet());
        sortedOwners.sort(String::compareTo);
        Query insertCursorTemplate = JooqSupport.insertIgnore(
                dsl,
                dsl.insertInto(
                                IM_CONVERSATION_VERSION_CURSOR,
                                IM_CONVERSATION_VERSION_CURSOR.OWNER_USER_ID,
                                IM_CONVERSATION_VERSION_CURSOR.VERSION_ID,
                                IM_CONVERSATION_VERSION_CURSOR.VERSION,
                                IM_CONVERSATION_VERSION_CURSOR.UPDATED_AT)
                        .values((String) null, (String) null, (Long) null, (Long) null),
                IM_CONVERSATION_VERSION_CURSOR.OWNER_USER_ID);
        Query updateCursorTemplate = dsl.update(IM_CONVERSATION_VERSION_CURSOR)
                .set(IM_CONVERSATION_VERSION_CURSOR.VERSION, (Long) null)
                .set(IM_CONVERSATION_VERSION_CURSOR.UPDATED_AT, (Long) null)
                .where(IM_CONVERSATION_VERSION_CURSOR.OWNER_USER_ID.eq((String) null));
        Query insertLogTemplate = JooqSupport.insertIgnore(
                dsl,
                dsl.insertInto(
                                IM_CONVERSATION_VERSION_LOG,
                                IM_CONVERSATION_VERSION_LOG.LOG_ID,
                                IM_CONVERSATION_VERSION_LOG.OWNER_USER_ID,
                                IM_CONVERSATION_VERSION_LOG.VERSION_ID,
                                IM_CONVERSATION_VERSION_LOG.VERSION,
                                IM_CONVERSATION_VERSION_LOG.CONVERSATION_ID,
                                IM_CONVERSATION_VERSION_LOG.OPERATION,
                                IM_CONVERSATION_VERSION_LOG.IDEMPOTENCY_KEY,
                                IM_CONVERSATION_VERSION_LOG.CREATED_AT)
                        .values(
                                (String) null, (String) null, (String) null, (Long) null,
                                (String) null, (String) null, (String) null, (Long) null),
                IM_CONVERSATION_VERSION_LOG.LOG_ID);
        long now = System.currentTimeMillis();
        // 全部分片收口至同一可重试事务边界：跨分片失败整批回滚，死锁与并发首次游标初始化冲突仅在顶层完整回滚后重跑。
        JdbcSqlSupport.executeWithUpsertRetry(() ->
                transactionTemplate.executeWithoutResult(status -> {
                    for (List<String> chunk : JdbcSqlSupport.chunked(sortedOwners, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
                        BatchBindStep cursorInit = dsl.batch(insertCursorTemplate);
                        for (String owner : chunk) {
                            cursorInit.bind(owner, UUID.randomUUID().toString(), 0L, now);
                        }
                        cursorInit.execute();

                        Map<String, ImConversationVersionCursorRecord> cursors = new LinkedHashMap<>(chunk.size());
                        for (ImConversationVersionCursorRecord rec : dsl.selectFrom(IM_CONVERSATION_VERSION_CURSOR)
                                .where(IM_CONVERSATION_VERSION_CURSOR.OWNER_USER_ID.in(chunk))
                                .orderBy(IM_CONVERSATION_VERSION_CURSOR.OWNER_USER_ID.asc())
                                .forUpdate()
                                .fetch()) {
                            cursors.put(rec.getOwnerUserId(), rec);
                        }

                        // 锁齐游标后以当前读（FOR UPDATE）一次性批量校验同分片幂等键，规避 REPEATABLE READ 旧快照。
                        Set<String> chunkIdempotencyKeys = new LinkedHashSet<>();
                        for (String owner : chunk) {
                            for (VersionLogEntry item : byOwner.get(owner)) {
                                if (item.idempotencyKey() != null) {
                                    chunkIdempotencyKeys.add(item.idempotencyKey());
                                }
                            }
                        }
                        Set<String> existingPairs = new HashSet<>();
                        if (!chunkIdempotencyKeys.isEmpty()) {
                            for (List<String> keyChunk : JdbcSqlSupport.chunked(chunkIdempotencyKeys)) {
                                for (Record2<String, String> existing : dsl.select(
                                                IM_CONVERSATION_VERSION_LOG.OWNER_USER_ID,
                                                IM_CONVERSATION_VERSION_LOG.IDEMPOTENCY_KEY)
                                        .from(IM_CONVERSATION_VERSION_LOG)
                                        .where(IM_CONVERSATION_VERSION_LOG.OWNER_USER_ID.in(chunk))
                                        .and(IM_CONVERSATION_VERSION_LOG.IDEMPOTENCY_KEY.in(keyChunk))
                                        .forUpdate()
                                        .fetch()) {
                                    String existingOwner = existing.get(IM_CONVERSATION_VERSION_LOG.OWNER_USER_ID);
                                    String existingKey = existing.get(IM_CONVERSATION_VERSION_LOG.IDEMPOTENCY_KEY);
                                    if (existingOwner != null && existingKey != null) {
                                        existingPairs.add(ownerIdempotencyPair(existingOwner, existingKey));
                                    }
                                }
                            }
                        }

                        BatchBindStep cursorUpdates = dsl.batch(updateCursorTemplate);
                        BatchBindStep logBatch = dsl.batch(insertLogTemplate);
                        int updatedCount = 0;
                        int boundLogs = 0;
                        for (String owner : chunk) {
                            ImConversationVersionCursorRecord rec = cursors.get(owner);
                            if (rec == null) {
                                throw new IllegalStateException(
                                        "Conversation version cursor missing after lock: " + owner);
                            }
                            List<VersionLogEntry> ownerEntries = byOwner.get(owner);
                            List<VersionLogEntry> newEntries = existingPairs.isEmpty()
                                    ? ownerEntries
                                    : filterNewEntries(owner, ownerEntries, existingPairs);
                            if (newEntries.isEmpty()) {
                                continue;
                            }
                            long baseVersion = JooqSupport.longOrZero(rec.getVersion());
                            long endVersion = baseVersion + newEntries.size();
                            cursorUpdates.bind(endVersion, now, owner);
                            updatedCount++;
                            for (int i = 0; i < newEntries.size(); i++) {
                                VersionLogEntry item = newEntries.get(i);
                                long nextVersion = baseVersion + i + 1L;
                                String logId = owner + ":" + rec.getVersionId() + ":" + nextVersion;
                                logBatch.bind(
                                        logId,
                                        owner,
                                        rec.getVersionId(),
                                        nextVersion,
                                        item.conversationId(),
                                        item.operation().name(),
                                        item.idempotencyKey(),
                                        now);
                                boundLogs++;
                            }
                        }
                        if (updatedCount > 0) {
                            cursorUpdates.execute();
                        }
                        if (boundLogs > 0) {
                            logBatch.execute();
                        }
                    }
                }));
    }

    @Override
    public ConversationVersionLog appendIdempotent(
            String ownerUserId,
            String conversationId,
            ConversationVersionOperation operation,
            String idempotencyKey) {
        if (JdbcSqlSupport.isBlank(ownerUserId) || JdbcSqlSupport.isBlank(conversationId) || operation == null) {
            return null;
        }
        String normalizedKey = JdbcSqlSupport.isBlank(idempotencyKey) ? null : idempotencyKey;
        return JdbcSqlSupport.executeWithUpsertRetry(() ->
                transactionTemplate.execute(status -> {
                    long now = System.currentTimeMillis();
                    ImConversationVersionCursorRecord cursor = lockOrInitializeCursor(ownerUserId, now);
                    if (normalizedKey != null) {
                        // 锁定游标后以当前读（FOR UPDATE）检查幂等键，规避 MySQL REPEATABLE READ 旧快照。
                        Optional<ConversationVersionLog> existing =
                                findByIdempotencyKeyCurrentRead(ownerUserId, normalizedKey);
                        if (existing.isPresent()) {
                            return existing.get();
                        }
                    }
                    long nextVersion = JooqSupport.longOrZero(cursor.getVersion()) + 1L;
                    dsl.update(IM_CONVERSATION_VERSION_CURSOR)
                            .set(IM_CONVERSATION_VERSION_CURSOR.VERSION, nextVersion)
                            .set(IM_CONVERSATION_VERSION_CURSOR.UPDATED_AT, now)
                            .where(IM_CONVERSATION_VERSION_CURSOR.OWNER_USER_ID.eq(ownerUserId))
                            .execute();

                    String logId = ownerUserId + ":" + cursor.getVersionId() + ":" + nextVersion;
                    int inserted = JooqSupport.insertIgnore(
                                    dsl,
                                    dsl.insertInto(
                                                    IM_CONVERSATION_VERSION_LOG,
                                                    IM_CONVERSATION_VERSION_LOG.LOG_ID,
                                                    IM_CONVERSATION_VERSION_LOG.OWNER_USER_ID,
                                                    IM_CONVERSATION_VERSION_LOG.VERSION_ID,
                                                    IM_CONVERSATION_VERSION_LOG.VERSION,
                                                    IM_CONVERSATION_VERSION_LOG.CONVERSATION_ID,
                                                    IM_CONVERSATION_VERSION_LOG.OPERATION,
                                                    IM_CONVERSATION_VERSION_LOG.IDEMPOTENCY_KEY,
                                                    IM_CONVERSATION_VERSION_LOG.CREATED_AT)
                                            .values(
                                                    logId,
                                                    ownerUserId,
                                                    cursor.getVersionId(),
                                                    nextVersion,
                                                    conversationId,
                                                    operation.name(),
                                                    normalizedKey,
                                                    now),
                                    IM_CONVERSATION_VERSION_LOG.LOG_ID)
                            .execute();
                    if (inserted == 0 && normalizedKey != null) {
                        Optional<ConversationVersionLog> winner =
                                findByIdempotencyKeyCurrentRead(ownerUserId, normalizedKey);
                        if (winner.isPresent()) {
                            return winner.get();
                        }
                    }
                    ConversationVersionLog log = new ConversationVersionLog();
                    log.setId(logId);
                    log.setOwnerUserId(ownerUserId);
                    log.setVersionId(cursor.getVersionId());
                    log.setVersion(nextVersion);
                    log.setConversationId(conversationId);
                    log.setOperation(operation);
                    log.setCreatedAt(now);
                    return log;
                }));
    }

    private ImConversationVersionCursorRecord lockOrInitializeCursor(String ownerUserId, long now) {
        int updated = dsl.update(IM_CONVERSATION_VERSION_CURSOR)
                .set(IM_CONVERSATION_VERSION_CURSOR.UPDATED_AT, now)
                .where(IM_CONVERSATION_VERSION_CURSOR.OWNER_USER_ID.eq(ownerUserId))
                .execute();
        if (updated == 0) {
            JooqSupport.insertIgnore(
                            dsl,
                            dsl.insertInto(
                                            IM_CONVERSATION_VERSION_CURSOR,
                                            IM_CONVERSATION_VERSION_CURSOR.OWNER_USER_ID,
                                            IM_CONVERSATION_VERSION_CURSOR.VERSION_ID,
                                            IM_CONVERSATION_VERSION_CURSOR.VERSION,
                                            IM_CONVERSATION_VERSION_CURSOR.UPDATED_AT)
                                    .values(ownerUserId, UUID.randomUUID().toString(), 0L, now),
                            IM_CONVERSATION_VERSION_CURSOR.OWNER_USER_ID)
                    .execute();
            dsl.update(IM_CONVERSATION_VERSION_CURSOR)
                    .set(IM_CONVERSATION_VERSION_CURSOR.UPDATED_AT, now)
                    .where(IM_CONVERSATION_VERSION_CURSOR.OWNER_USER_ID.eq(ownerUserId))
                    .execute();
        }
        ImConversationVersionCursorRecord rec = dsl.selectFrom(IM_CONVERSATION_VERSION_CURSOR)
                .where(IM_CONVERSATION_VERSION_CURSOR.OWNER_USER_ID.eq(ownerUserId))
                .fetchOne();
        if (rec == null) {
            throw new IllegalStateException("Conversation version cursor allocation failed: " + ownerUserId);
        }
        return rec;
    }

    @Override
    public Optional<ConversationVersionAnchor> findAnchor(String ownerUserId) {
        if (JdbcSqlSupport.isBlank(ownerUserId)) {
            return Optional.empty();
        }
        ImConversationVersionCursorRecord rec = dsl.selectFrom(IM_CONVERSATION_VERSION_CURSOR)
                .where(IM_CONVERSATION_VERSION_CURSOR.OWNER_USER_ID.eq(ownerUserId))
                .fetchOne();
        if (rec == null) {
            return Optional.empty();
        }
        return Optional.of(new ConversationVersionAnchor(
                rec.getOwnerUserId(),
                rec.getVersionId(),
                JooqSupport.longOrZero(rec.getVersion()),
                JooqSupport.longOrZero(rec.getUpdatedAt())));
    }

    @Override
    public Optional<ConversationVersionLog> findLatest(String ownerUserId) {
        if (JdbcSqlSupport.isBlank(ownerUserId)) {
            return Optional.empty();
        }
        Optional<ConversationVersionAnchor> anchor = findAnchor(ownerUserId);
        ImConversationVersionLogRecord rec = anchor.isPresent()
                ? dsl.selectFrom(IM_CONVERSATION_VERSION_LOG)
                        .where(IM_CONVERSATION_VERSION_LOG.OWNER_USER_ID.eq(ownerUserId))
                        .and(IM_CONVERSATION_VERSION_LOG.VERSION_ID.eq(anchor.get().versionId()))
                        .orderBy(IM_CONVERSATION_VERSION_LOG.VERSION.desc())
                        .limit(1)
                        .fetchOne()
                : dsl.selectFrom(IM_CONVERSATION_VERSION_LOG)
                        .where(IM_CONVERSATION_VERSION_LOG.OWNER_USER_ID.eq(ownerUserId))
                        .orderBy(IM_CONVERSATION_VERSION_LOG.VERSION.desc())
                        .limit(1)
                        .fetchOne();
        return rec == null ? Optional.empty() : Optional.of(toDomain(rec));
    }

    @Override
    public Optional<ConversationVersionLog> findEarliest(String ownerUserId, String versionId) {
        if (JdbcSqlSupport.isBlank(ownerUserId) || JdbcSqlSupport.isBlank(versionId)) {
            return Optional.empty();
        }
        ImConversationVersionLogRecord rec = dsl.selectFrom(IM_CONVERSATION_VERSION_LOG)
                .where(IM_CONVERSATION_VERSION_LOG.OWNER_USER_ID.eq(ownerUserId))
                .and(IM_CONVERSATION_VERSION_LOG.VERSION_ID.eq(versionId))
                .orderBy(IM_CONVERSATION_VERSION_LOG.VERSION.asc())
                .limit(1)
                .fetchOne();
        return rec == null ? Optional.empty() : Optional.of(toDomain(rec));
    }

    @Override
    public List<ConversationVersionLog> findAfter(String ownerUserId, String versionId, long version, int limit) {
        if (JdbcSqlSupport.isBlank(ownerUserId) || JdbcSqlSupport.isBlank(versionId)) {
            return new ArrayList<>();
        }
        int effectiveLimit = limit <= 0 ? 200 : Math.min(limit, 2_000);
        return new ArrayList<>(dsl.selectFrom(IM_CONVERSATION_VERSION_LOG)
                .where(IM_CONVERSATION_VERSION_LOG.OWNER_USER_ID.eq(ownerUserId))
                .and(IM_CONVERSATION_VERSION_LOG.VERSION_ID.eq(versionId))
                .and(IM_CONVERSATION_VERSION_LOG.VERSION.gt(version))
                .orderBy(IM_CONVERSATION_VERSION_LOG.VERSION.asc())
                .limit(effectiveLimit)
                .fetch(JdbcConversationVersionLogRepository::toDomain));
    }

    /**
     * 按主键顺序有界批量清理保留窗口之前的历史版本日志（替代 Mongo 180 天 TTL 索引），保留锚点表不动。
     */
    public int deleteLogsCreatedBefore(long cutoffEpochMillis) {
        return deleteLogsCreatedBefore(cutoffEpochMillis, DEFAULT_DELETE_BATCH);
    }

    public int deleteLogsCreatedBefore(long cutoffEpochMillis, int batchLimit) {
        int limit = Math.max(1, batchLimit);
        Integer deleted = transactionTemplate.execute(status -> {
            List<String> logIds = new ArrayList<>(dsl.select(IM_CONVERSATION_VERSION_LOG.LOG_ID)
                    .from(IM_CONVERSATION_VERSION_LOG)
                    .where(IM_CONVERSATION_VERSION_LOG.CREATED_AT.gt(0L))
                    .and(IM_CONVERSATION_VERSION_LOG.CREATED_AT.lt(cutoffEpochMillis))
                    .orderBy(IM_CONVERSATION_VERSION_LOG.CREATED_AT.asc())
                    .limit(limit)
                    .forUpdate()
                    .skipLocked()
                    .fetch(IM_CONVERSATION_VERSION_LOG.LOG_ID));
            if (logIds.isEmpty()) {
                return 0;
            }
            logIds.sort(String::compareTo);
            int removed = 0;
            for (List<String> chunk : JdbcSqlSupport.chunked(logIds)) {
                removed += dsl.deleteFrom(IM_CONVERSATION_VERSION_LOG)
                        .where(IM_CONVERSATION_VERSION_LOG.LOG_ID.in(chunk))
                        .execute();
            }
            return removed;
        });
        return deleted == null ? 0 : deleted;
    }

    private Optional<ConversationVersionLog> findByIdempotencyKeyCurrentRead(
            String ownerUserId,
            String idempotencyKey) {
        ImConversationVersionLogRecord rec = dsl.selectFrom(IM_CONVERSATION_VERSION_LOG)
                .where(IM_CONVERSATION_VERSION_LOG.OWNER_USER_ID.eq(ownerUserId))
                .and(IM_CONVERSATION_VERSION_LOG.IDEMPOTENCY_KEY.eq(idempotencyKey))
                .limit(1)
                .forUpdate()
                .fetchOne();
        return rec == null ? Optional.empty() : Optional.of(toDomain(rec));
    }

    private static List<VersionLogEntry> filterNewEntries(
            String owner,
            List<VersionLogEntry> ownerEntries,
            Set<String> existingPairs) {
        List<VersionLogEntry> newEntries = new ArrayList<>(ownerEntries.size());
        for (VersionLogEntry item : ownerEntries) {
            if (item.idempotencyKey() == null
                    || !existingPairs.contains(ownerIdempotencyPair(owner, item.idempotencyKey()))) {
                newEntries.add(item);
            }
        }
        return newEntries;
    }

    private static String ownerIdempotencyPair(String ownerUserId, String idempotencyKey) {
        return ownerUserId + '\0' + idempotencyKey;
    }

    private static ConversationVersionLog toDomain(ImConversationVersionLogRecord rec) {
        ConversationVersionLog log = new ConversationVersionLog();
        log.setId(rec.getLogId());
        log.setOwnerUserId(rec.getOwnerUserId());
        log.setVersionId(rec.getVersionId());
        log.setVersion(JooqSupport.longOrZero(rec.getVersion()));
        log.setConversationId(rec.getConversationId());
        log.setOperation(ConversationVersionOperation.valueOf(rec.getOperation()));
        log.setCreatedAt(JooqSupport.longOrZero(rec.getCreatedAt()));
        return log;
    }
}
