package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.ConversationVersionLog;
import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImConversationVersionCursorRecord;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImConversationVersionLogRecord;
import org.jooq.BatchBindStep;
import org.jooq.DSLContext;
import org.jooq.Query;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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
     * 单事务分块批量追加多用户版本日志：按 {@code owner_user_id} 升序防死锁，将 500 人建群由 2,000 次串行 SQL 收敛为批写。
     */
    @Override
    public void appendBatch(
            List<String> ownerUserIds,
            String conversationId,
            ConversationVersionOperation operation) {
        if (ownerUserIds == null || ownerUserIds.isEmpty()
                || JdbcSqlSupport.isBlank(conversationId) || operation == null) {
            return;
        }
        List<String> sortedOwners = new ArrayList<>(JdbcSqlSupport.distinctNonBlank(ownerUserIds));
        if (sortedOwners.isEmpty()) {
            return;
        }
        sortedOwners.sort(String::compareTo);
        if (sortedOwners.size() == 1) {
            append(sortedOwners.get(0), conversationId, operation);
            return;
        }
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
        for (List<String> chunk : JdbcSqlSupport.chunked(sortedOwners, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
            JdbcSqlSupport.executeWithDeadlockRetry(() ->
                    transactionTemplate.executeWithoutResult(status -> {
                        BatchBindStep cursorInit = dsl.batch(insertCursorTemplate);
                        for (String owner : chunk) {
                            cursorInit.bind(owner, UUID.randomUUID().toString(), 0L, now);
                        }
                        cursorInit.execute();

                        dsl.update(IM_CONVERSATION_VERSION_CURSOR)
                                .set(
                                        IM_CONVERSATION_VERSION_CURSOR.VERSION,
                                        IM_CONVERSATION_VERSION_CURSOR.VERSION.plus(1L))
                                .set(IM_CONVERSATION_VERSION_CURSOR.UPDATED_AT, now)
                                .where(IM_CONVERSATION_VERSION_CURSOR.OWNER_USER_ID.in(chunk))
                                .execute();

                        Map<String, ImConversationVersionCursorRecord> cursors = new LinkedHashMap<>(chunk.size());
                        for (ImConversationVersionCursorRecord rec : dsl.selectFrom(IM_CONVERSATION_VERSION_CURSOR)
                                .where(IM_CONVERSATION_VERSION_CURSOR.OWNER_USER_ID.in(chunk))
                                .fetch()) {
                            cursors.put(rec.getOwnerUserId(), rec);
                        }

                        BatchBindStep logBatch = dsl.batch(insertLogTemplate);
                        int bound = 0;
                        for (String owner : chunk) {
                            ImConversationVersionCursorRecord rec = cursors.get(owner);
                            if (rec == null) {
                                continue;
                            }
                            long nextVersion = JooqSupport.longOrZero(rec.getVersion());
                            String logId = owner + ":" + rec.getVersionId() + ":" + nextVersion;
                            logBatch.bind(
                                    logId,
                                    owner,
                                    rec.getVersionId(),
                                    nextVersion,
                                    conversationId,
                                    operation.name(),
                                    null,
                                    now);
                            bound++;
                        }
                        if (bound > 0) {
                            logBatch.execute();
                        }
                    }));
        }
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
        return JdbcSqlSupport.executeWithDeadlockRetry(() ->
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
