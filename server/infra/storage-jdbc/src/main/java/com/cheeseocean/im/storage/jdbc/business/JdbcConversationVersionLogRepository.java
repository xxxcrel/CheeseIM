package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.ConversationVersionLog;
import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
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
 * <p>版本游标持久化在 {@code im_conversation_version_cursor}，单行 {@code FOR UPDATE} 递增版本号；
 * 幂等追加在同事务内先查 {@code (owner_user_id, idempotency_key)}，确保重复请求不递增版本号。</p>
 *
 * @author xxxcrel
 */
public class JdbcConversationVersionLogRepository implements ConversationVersionLogRepository {

    private static final String SELECT_LOG_COLUMNS = """
            SELECT log_id, owner_user_id, version_id, version, conversation_id, operation, created_at
            FROM im_conversation_version_log
            """;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final SqlDialect dialect;
    private final RowMapper<ConversationVersionLog> logRowMapper;

    public JdbcConversationVersionLogRepository(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        this.logRowMapper = this::mapLog;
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
        return transactionTemplate.execute(status -> {
            if (normalizedKey != null) {
                Optional<ConversationVersionLog> existing = findByIdempotencyKey(ownerUserId, normalizedKey);
                if (existing.isPresent()) {
                    return existing.get();
                }
            }
            long now = System.currentTimeMillis();
            CursorRow cursor = lockOrInitializeCursor(ownerUserId, now);
            if (normalizedKey != null) {
                Optional<ConversationVersionLog> raced = findByIdempotencyKey(ownerUserId, normalizedKey);
                if (raced.isPresent()) {
                    return raced.get();
                }
            }
            long nextVersion = cursor.version() + 1L;
            jdbcTemplate.update(
                    "UPDATE im_conversation_version_cursor SET version = ?, updated_at = ? WHERE owner_user_id = ?",
                    nextVersion,
                    now,
                    ownerUserId);

            String logId = ownerUserId + ":" + cursor.versionId() + ":" + nextVersion;
            int inserted = jdbcTemplate.update(
                    dialect.insertVersionLogIgnoreSql(),
                    logId,
                    ownerUserId,
                    cursor.versionId(),
                    nextVersion,
                    conversationId,
                    operation.name(),
                    normalizedKey,
                    now);
            if (inserted == 0 && normalizedKey != null) {
                Optional<ConversationVersionLog> winner = findByIdempotencyKey(ownerUserId, normalizedKey);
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
        });
    }

    private CursorRow lockOrInitializeCursor(String ownerUserId, long now) {
        jdbcTemplate.update(
                dialect.insertVersionCursorIgnoreSql(),
                ownerUserId,
                UUID.randomUUID().toString(),
                0L,
                now);
        List<CursorRow> rows = jdbcTemplate.query(
                "SELECT version_id, version, updated_at FROM im_conversation_version_cursor WHERE owner_user_id = ? FOR UPDATE",
                (rs, rowNum) -> new CursorRow(
                        rs.getString("version_id"),
                        rs.getLong("version"),
                        rs.getLong("updated_at")),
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
        List<ConversationVersionAnchor> rows = jdbcTemplate.query(
                "SELECT version_id, version, updated_at FROM im_conversation_version_cursor WHERE owner_user_id = ?",
                (rs, rowNum) -> new ConversationVersionAnchor(
                        ownerUserId,
                        rs.getString("version_id"),
                        rs.getLong("version"),
                        rs.getLong("updated_at")),
                ownerUserId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public Optional<ConversationVersionLog> findLatest(String ownerUserId) {
        if (JdbcSqlSupport.isBlank(ownerUserId)) {
            return Optional.empty();
        }
        Optional<ConversationVersionAnchor> anchor = findAnchor(ownerUserId);
        if (anchor.isPresent()) {
            List<ConversationVersionLog> rows = jdbcTemplate.query(
                    SELECT_LOG_COLUMNS
                            + "WHERE owner_user_id = ? AND version_id = ? ORDER BY version DESC LIMIT 1",
                    logRowMapper,
                    ownerUserId,
                    anchor.get().versionId());
            return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
        }
        List<ConversationVersionLog> rows = jdbcTemplate.query(
                SELECT_LOG_COLUMNS + "WHERE owner_user_id = ? ORDER BY version DESC LIMIT 1",
                logRowMapper,
                ownerUserId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public Optional<ConversationVersionLog> findEarliest(String ownerUserId, String versionId) {
        if (JdbcSqlSupport.isBlank(ownerUserId) || JdbcSqlSupport.isBlank(versionId)) {
            return Optional.empty();
        }
        List<ConversationVersionLog> rows = jdbcTemplate.query(
                SELECT_LOG_COLUMNS
                        + "WHERE owner_user_id = ? AND version_id = ? ORDER BY version ASC LIMIT 1",
                logRowMapper,
                ownerUserId,
                versionId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public List<ConversationVersionLog> findAfter(String ownerUserId, String versionId, long version, int limit) {
        if (JdbcSqlSupport.isBlank(ownerUserId) || JdbcSqlSupport.isBlank(versionId)) {
            return new ArrayList<>();
        }
        int effectiveLimit = limit <= 0 ? 200 : limit;
        return new ArrayList<>(jdbcTemplate.query(
                SELECT_LOG_COLUMNS
                        + "WHERE owner_user_id = ? AND version_id = ? AND version > ? ORDER BY version ASC LIMIT ?",
                logRowMapper,
                ownerUserId,
                versionId,
                version,
                effectiveLimit));
    }

    /**
     * 清理保留窗口之前的历史版本日志（替代 Mongo 180 天 TTL 索引），保留锚点表不动。
     */
    public int deleteLogsCreatedBefore(long cutoffEpochMillis) {
        return jdbcTemplate.update(
                "DELETE FROM im_conversation_version_log WHERE created_at > 0 AND created_at < ?",
                cutoffEpochMillis);
    }

    private Optional<ConversationVersionLog> findByIdempotencyKey(String ownerUserId, String idempotencyKey) {
        List<ConversationVersionLog> rows = jdbcTemplate.query(
                SELECT_LOG_COLUMNS + "WHERE owner_user_id = ? AND idempotency_key = ? LIMIT 1",
                logRowMapper,
                ownerUserId,
                idempotencyKey);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    private ConversationVersionLog mapLog(ResultSet rs, int rowNum) throws SQLException {
        ConversationVersionLog log = new ConversationVersionLog();
        log.setId(rs.getString("log_id"));
        log.setOwnerUserId(rs.getString("owner_user_id"));
        log.setVersionId(rs.getString("version_id"));
        log.setVersion(rs.getLong("version"));
        log.setConversationId(rs.getString("conversation_id"));
        log.setOperation(ConversationVersionOperation.valueOf(rs.getString("operation")));
        log.setCreatedAt(rs.getLong("created_at"));
        return log;
    }

    private record CursorRow(String versionId, long version, long updatedAt) {
    }
}
