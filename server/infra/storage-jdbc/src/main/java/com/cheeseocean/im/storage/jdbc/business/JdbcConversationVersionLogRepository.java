package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.ConversationVersionLog;
import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import com.cheeseocean.im.storage.jdbc.table.Column;
import com.cheeseocean.im.storage.jdbc.table.TableSpec;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * {@link ConversationVersionLogRepository} 的关系型共享 JDBC 实现。
 *
 * <p>版本游标通过直接 {@code UPDATE} 加排他行锁避免 S→X 死锁；幂等检查在锁定游标后以
 * {@code FOR UPDATE} 当前读执行，消除 MySQL {@code REPEATABLE READ} 脏快照导致的版本空洞与幽灵返回。</p>
 *
 * @author xxxcrel
 */
public class JdbcConversationVersionLogRepository implements ConversationVersionLogRepository {

    private static final int DEFAULT_DELETE_BATCH = 500;

    private static final Column<CursorRow, String> CURSOR_OWNER_USER_ID =
            Column.string("owner_user_id", CursorRow::ownerUserId);
    private static final Column<CursorRow, String> CURSOR_VERSION_ID =
            Column.string("version_id", CursorRow::versionId);
    private static final Column<CursorRow, Long> CURSOR_VERSION =
            Column.int64("version", CursorRow::version);
    private static final Column<CursorRow, Long> CURSOR_UPDATED_AT =
            Column.int64("updated_at", CursorRow::updatedAt);

    private static final TableSpec<CursorRow> CURSOR_TABLE = TableSpec.<CursorRow>builder("im_conversation_version_cursor")
            .pk(CURSOR_OWNER_USER_ID)
            .column(CURSOR_VERSION_ID)
            .column(CURSOR_VERSION)
            .column(CURSOR_UPDATED_AT)
            .rowMapper((rs, rowNum) -> new CursorRow(
                    CURSOR_OWNER_USER_ID.read(rs),
                    CURSOR_VERSION_ID.read(rs),
                    CURSOR_VERSION.read(rs),
                    CURSOR_UPDATED_AT.read(rs)))
            .build();

    private static final Column<LogRow, String> LOG_ID = Column.string("log_id", LogRow::logId);
    private static final Column<LogRow, String> LOG_OWNER_USER_ID = Column.string("owner_user_id", LogRow::ownerUserId);
    private static final Column<LogRow, String> LOG_VERSION_ID = Column.string("version_id", LogRow::versionId);
    private static final Column<LogRow, Long> LOG_VERSION = Column.int64("version", LogRow::version);
    private static final Column<LogRow, String> LOG_CONVERSATION_ID = Column.string("conversation_id", LogRow::conversationId);
    private static final Column<LogRow, String> LOG_OPERATION = Column.string("operation", LogRow::operation);
    private static final Column<LogRow, String> LOG_IDEMPOTENCY_KEY = Column.string("idempotency_key", LogRow::idempotencyKey);
    private static final Column<LogRow, Long> LOG_CREATED_AT = Column.int64("created_at", LogRow::createdAt);

    private static final TableSpec<LogRow> LOG_TABLE = TableSpec.<LogRow>builder("im_conversation_version_log")
            .pk(LOG_ID)
            .column(LOG_OWNER_USER_ID)
            .column(LOG_VERSION_ID)
            .column(LOG_VERSION)
            .column(LOG_CONVERSATION_ID)
            .column(LOG_OPERATION)
            .column(LOG_IDEMPOTENCY_KEY)
            .column(LOG_CREATED_AT)
            .build();

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final SqlDialect dialect;
    private final String insertCursorIgnoreSql;
    private final String insertLogIgnoreSql;

    public JdbcConversationVersionLogRepository(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        this.insertCursorIgnoreSql = dialect.insertIgnore(CURSOR_TABLE);
        this.insertLogIgnoreSql = dialect.insertIgnore(LOG_TABLE, List.of(LOG_OWNER_USER_ID, LOG_IDEMPOTENCY_KEY));
    }

    @Override
    public ConversationVersionLog append(
            String ownerUserId,
            String conversationId,
            ConversationVersionOperation operation) {
        return appendIdempotent(ownerUserId, conversationId, operation, null);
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
                    CursorRow cursor = lockOrInitializeCursor(ownerUserId, now);
                    if (normalizedKey != null) {
                        // 锁定游标后以当前读（FOR UPDATE）检查幂等键，规避 MySQL REPEATABLE READ 旧快照。
                        Optional<ConversationVersionLog> existing =
                                findByIdempotencyKeyCurrentRead(ownerUserId, normalizedKey);
                        if (existing.isPresent()) {
                            return existing.get();
                        }
                    }
                    long nextVersion = cursor.version() + 1L;
                    jdbcTemplate.update(
                            "UPDATE im_conversation_version_cursor SET version = ?, updated_at = ? WHERE owner_user_id = ?",
                            nextVersion,
                            now,
                            ownerUserId);

                    String logId = ownerUserId + ":" + cursor.versionId() + ":" + nextVersion;
                    LogRow logRow = new LogRow(
                            logId,
                            ownerUserId,
                            cursor.versionId(),
                            nextVersion,
                            conversationId,
                            operation.name(),
                            normalizedKey,
                            now);
                    int inserted = jdbcTemplate.update(insertLogIgnoreSql, LOG_TABLE.setter(logRow));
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
                    log.setVersionId(cursor.versionId());
                    log.setVersion(nextVersion);
                    log.setConversationId(conversationId);
                    log.setOperation(operation);
                    log.setCreatedAt(now);
                    return log;
                }));
    }

    private CursorRow lockOrInitializeCursor(String ownerUserId, long now) {
        int updated = jdbcTemplate.update(
                "UPDATE im_conversation_version_cursor SET updated_at = ? WHERE owner_user_id = ?",
                now,
                ownerUserId);
        if (updated == 0) {
            jdbcTemplate.update(
                    insertCursorIgnoreSql,
                    CURSOR_TABLE.setter(new CursorRow(ownerUserId, UUID.randomUUID().toString(), 0L, now)));
            jdbcTemplate.update(
                    "UPDATE im_conversation_version_cursor SET updated_at = ? WHERE owner_user_id = ?",
                    now,
                    ownerUserId);
        }
        List<CursorRow> rows = jdbcTemplate.query(
                CURSOR_TABLE.selectByPkSql(),
                CURSOR_TABLE.rowMapper(),
                ownerUserId);
        if (rows.isEmpty()) {
            throw new IllegalStateException("Conversation version cursor allocation failed: " + ownerUserId);
        }
        return rows.get(0);
    }

    @Override
    public Optional<ConversationVersionAnchor> findAnchor(String ownerUserId) {
        if (JdbcSqlSupport.isBlank(ownerUserId)) {
            return Optional.empty();
        }
        List<CursorRow> rows = jdbcTemplate.query(
                CURSOR_TABLE.selectByPkSql(),
                CURSOR_TABLE.rowMapper(),
                ownerUserId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        CursorRow row = rows.get(0);
        return Optional.of(new ConversationVersionAnchor(
                row.ownerUserId(),
                row.versionId(),
                row.version(),
                row.updatedAt()));
    }

    @Override
    public Optional<ConversationVersionLog> findLatest(String ownerUserId) {
        if (JdbcSqlSupport.isBlank(ownerUserId)) {
            return Optional.empty();
        }
        Optional<ConversationVersionAnchor> anchor = findAnchor(ownerUserId);
        if (anchor.isPresent()) {
            List<ConversationVersionLog> rows = jdbcTemplate.query(
                    LOG_TABLE.selectFromSql()
                            + "WHERE owner_user_id = ? AND version_id = ? ORDER BY version DESC LIMIT 1",
                    JdbcConversationVersionLogRepository::mapLog,
                    ownerUserId,
                    anchor.get().versionId());
            return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
        }
        List<ConversationVersionLog> rows = jdbcTemplate.query(
                LOG_TABLE.selectFromSql() + "WHERE owner_user_id = ? ORDER BY version DESC LIMIT 1",
                JdbcConversationVersionLogRepository::mapLog,
                ownerUserId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public Optional<ConversationVersionLog> findEarliest(String ownerUserId, String versionId) {
        if (JdbcSqlSupport.isBlank(ownerUserId) || JdbcSqlSupport.isBlank(versionId)) {
            return Optional.empty();
        }
        List<ConversationVersionLog> rows = jdbcTemplate.query(
                LOG_TABLE.selectFromSql()
                        + "WHERE owner_user_id = ? AND version_id = ? ORDER BY version ASC LIMIT 1",
                JdbcConversationVersionLogRepository::mapLog,
                ownerUserId,
                versionId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public List<ConversationVersionLog> findAfter(String ownerUserId, String versionId, long version, int limit) {
        if (JdbcSqlSupport.isBlank(ownerUserId) || JdbcSqlSupport.isBlank(versionId)) {
            return new ArrayList<>();
        }
        int effectiveLimit = limit <= 0 ? 200 : Math.min(limit, 2_000);
        return new ArrayList<>(jdbcTemplate.query(
                LOG_TABLE.selectFromSql()
                        + "WHERE owner_user_id = ? AND version_id = ? AND version > ? ORDER BY version ASC LIMIT ?",
                JdbcConversationVersionLogRepository::mapLog,
                ownerUserId,
                versionId,
                version,
                effectiveLimit));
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
            List<String> logIds = jdbcTemplate.query(
                    "SELECT log_id FROM im_conversation_version_log "
                            + "WHERE created_at > 0 AND created_at < ? "
                            + "ORDER BY log_id ASC LIMIT ? " + dialect.forUpdateSkipLocked(),
                    (rs, rowNum) -> rs.getString(1),
                    cutoffEpochMillis,
                    limit);
            if (logIds.isEmpty()) {
                return 0;
            }
            int removed = 0;
            for (List<String> chunk : JdbcSqlSupport.chunked(logIds)) {
                String sql = "DELETE FROM im_conversation_version_log WHERE log_id IN ("
                        + JdbcSqlSupport.placeholders(chunk.size()) + ")";
                removed += jdbcTemplate.update(sql, chunk.toArray());
            }
            return removed;
        });
        return deleted == null ? 0 : deleted;
    }

    private Optional<ConversationVersionLog> findByIdempotencyKeyCurrentRead(
            String ownerUserId,
            String idempotencyKey) {
        List<ConversationVersionLog> rows = jdbcTemplate.query(
                LOG_TABLE.selectFromSql() + "WHERE owner_user_id = ? AND idempotency_key = ? LIMIT 1 FOR UPDATE",
                JdbcConversationVersionLogRepository::mapLog,
                ownerUserId,
                idempotencyKey);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    private static ConversationVersionLog mapLog(ResultSet rs, int rowNum) throws SQLException {
        ConversationVersionLog log = new ConversationVersionLog();
        log.setId(LOG_ID.read(rs));
        log.setOwnerUserId(LOG_OWNER_USER_ID.read(rs));
        log.setVersionId(LOG_VERSION_ID.read(rs));
        log.setVersion(LOG_VERSION.read(rs));
        log.setConversationId(LOG_CONVERSATION_ID.read(rs));
        log.setOperation(ConversationVersionOperation.valueOf(LOG_OPERATION.read(rs)));
        log.setCreatedAt(LOG_CREATED_AT.read(rs));
        return log;
    }

    private record CursorRow(String ownerUserId, String versionId, long version, long updatedAt) {
    }

    private record LogRow(
            String logId,
            String ownerUserId,
            String versionId,
            long version,
            String conversationId,
            String operation,
            String idempotencyKey,
            long createdAt) {
    }
}
