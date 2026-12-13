package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.enums.DltRedriveStatus;
import com.cheeseocean.im.common.core.queue.dlt.DltRedriveAuditStore;
import com.cheeseocean.im.common.core.queue.dlt.DltRedriveCommand;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import com.cheeseocean.im.storage.jdbc.table.Column;
import com.cheeseocean.im.storage.jdbc.table.TableSpec;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;

/**
 * {@link DltRedriveAuditStore} 的关系型共享 JDBC 实现。
 *
 * <p>采用先直接 INSERT、主键冲突后再对已存在行加 {@code FOR UPDATE} 校验身份与接管租约，
 * 避免间隙锁死锁；并对 {@code reason} 统一按列宽归一化，防止重试身份比对漂移。</p>
 *
 * @author xxxcrel
 */
public class JdbcDltRedriveAuditStore implements DltRedriveAuditStore {

    private static final int MAX_TEXT_LENGTH = 512;

    private static final Column<AuditRow, String> COL_OPERATION_ID =
            Column.string("operation_id", AuditRow::operationId);
    private static final Column<AuditRow, String> COL_SOURCE_TOPIC =
            Column.string("source_topic", AuditRow::sourceTopic);
    private static final Column<AuditRow, String> COL_DLT_TOPIC = Column.string("dlt_topic", AuditRow::dltTopic);
    private static final Column<AuditRow, Integer> COL_PARTITION_ID =
            Column.int32("partition_id", AuditRow::partition);
    private static final Column<AuditRow, Long> COL_DLT_OFFSET = Column.int64("dlt_offset", AuditRow::dltOffset);
    private static final Column<AuditRow, String> COL_CHECKSUM = Column.string("checksum", AuditRow::checksum);
    private static final Column<AuditRow, String> COL_OPERATOR_ID = Column.string("operator_id", AuditRow::operatorId);
    private static final Column<AuditRow, String> COL_REASON = Column.string("reason", AuditRow::reason);
    private static final Column<AuditRow, Integer> COL_STATUS = Column.int32("status", AuditRow::status);
    private static final Column<AuditRow, String> COL_OWNER_TOKEN = Column.string("owner_token", AuditRow::ownerToken);
    private static final Column<AuditRow, Long> COL_GENERATION = Column.int64("generation", AuditRow::generation);
    private static final Column<AuditRow, Long> COL_LEASE_UNTIL = Column.int64("lease_until", AuditRow::leaseUntil);
    private static final Column<AuditRow, Long> COL_CREATED_AT = Column.int64("created_at", AuditRow::createdAt);
    private static final Column<AuditRow, Long> COL_COMPLETED_AT = Column.int64("completed_at", AuditRow::completedAt);
    private static final Column<AuditRow, Long> COL_FAILED_AT = Column.int64("failed_at", AuditRow::failedAt);
    private static final Column<AuditRow, String> COL_ERROR = Column.string("error", AuditRow::error);

    private static final TableSpec<AuditRow> TABLE = TableSpec.<AuditRow>builder("im_dlt_redrive_audit")
            .pk(COL_OPERATION_ID)
            .column(COL_SOURCE_TOPIC)
            .column(COL_DLT_TOPIC)
            .column(COL_PARTITION_ID)
            .column(COL_DLT_OFFSET)
            .column(COL_CHECKSUM)
            .column(COL_OPERATOR_ID)
            .column(COL_REASON)
            .column(COL_STATUS)
            .column(COL_OWNER_TOKEN)
            .column(COL_GENERATION)
            .column(COL_LEASE_UNTIL)
            .column(COL_CREATED_AT)
            .column(COL_COMPLETED_AT)
            .column(COL_FAILED_AT)
            .column(COL_ERROR)
            .rowMapper(JdbcDltRedriveAuditStore::mapRow)
            .build();

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;

    public JdbcDltRedriveAuditStore(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
        Objects.requireNonNull(dialect, "dialect");
    }

    @Override
    public Claim claim(
            DltRedriveCommand command,
            String checksum,
            String ownerToken,
            long nowMillis,
            long leaseMillis) {
        Objects.requireNonNull(command, "command");
        if (JdbcSqlSupport.isBlank(command.operationId())
                || JdbcSqlSupport.isBlank(command.sourceTopic())
                || JdbcSqlSupport.isBlank(command.operatorId())
                || JdbcSqlSupport.isBlank(checksum)
                || JdbcSqlSupport.isBlank(ownerToken)) {
            throw new IllegalArgumentException("DLT redrive claim requires non-blank identity and ownerToken");
        }
        if (leaseMillis <= 0L) {
            throw new IllegalArgumentException("leaseMillis must be positive: " + leaseMillis);
        }
        String normalizedReason = truncate(command.reason(), MAX_TEXT_LENGTH);
        long leaseUntil = nowMillis + leaseMillis;
        try {
            AuditRow initial = new AuditRow(
                    command.operationId(),
                    command.sourceTopic(),
                    command.sourceTopic() + ".DLT",
                    command.partition(),
                    command.offset(),
                    checksum,
                    command.operatorId(),
                    normalizedReason,
                    DltRedriveStatus.PROCESSING.getCode(),
                    ownerToken,
                    1L,
                    leaseUntil,
                    nowMillis,
                    0L,
                    0L,
                    "");
            jdbcTemplate.update(TABLE.insertSql(), TABLE.setter(initial));
            return new Claim(ClaimStatus.ACQUIRED, 1L, leaseUntil);
        } catch (DuplicateKeyException ignored) {
            // 已存在记录：转入行锁接管路径。
        }

        return JdbcSqlSupport.executeWithDeadlockRetry(() ->
                transactionTemplate.execute(status -> {
                    AuditRow existing = lockRow(command.operationId());
                    if (existing == null) {
                        throw new IllegalStateException("DLT redrive claim returned no state: " + command.operationId());
                    }
                    validateIdentity(existing, command, checksum, normalizedReason);
                    if (existing.status() == DltRedriveStatus.COMPLETED.getCode()) {
                        return new Claim(ClaimStatus.COMPLETED, existing.generation(), 0L);
                    }
                    if (existing.leaseUntil() > nowMillis) {
                        return new Claim(ClaimStatus.BUSY, existing.generation(), existing.leaseUntil());
                    }

                    long nextGeneration = existing.generation() + 1L;
                    long nextLeaseUntil = nowMillis + leaseMillis;
                    jdbcTemplate.update(
                            """
                            UPDATE im_dlt_redrive_audit
                            SET status = ?, owner_token = ?, lease_until = ?, generation = ?, error = ''
                            WHERE operation_id = ?
                            """,
                            DltRedriveStatus.PROCESSING.getCode(),
                            ownerToken,
                            nextLeaseUntil,
                            nextGeneration,
                            command.operationId());
                    return new Claim(ClaimStatus.ACQUIRED, nextGeneration, nextLeaseUntil);
                }));
    }

    @Override
    public boolean complete(String operationId, String ownerToken, long generation, long completedAt) {
        return jdbcTemplate.update(
                """
                UPDATE im_dlt_redrive_audit
                SET status = ?, owner_token = '', lease_until = 0, completed_at = ?
                WHERE operation_id = ? AND status = ? AND owner_token = ? AND generation = ?
                """,
                DltRedriveStatus.COMPLETED.getCode(),
                completedAt,
                operationId,
                DltRedriveStatus.PROCESSING.getCode(),
                ownerToken,
                generation) == 1;
    }

    @Override
    public void fail(String operationId, String ownerToken, long generation, long failedAt, String error) {
        jdbcTemplate.update(
                """
                UPDATE im_dlt_redrive_audit
                SET status = ?, owner_token = '', lease_until = 0, failed_at = ?, error = ?
                WHERE operation_id = ? AND status = ? AND owner_token = ? AND generation = ?
                """,
                DltRedriveStatus.FAILED.getCode(),
                failedAt,
                truncate(error, MAX_TEXT_LENGTH),
                operationId,
                DltRedriveStatus.PROCESSING.getCode(),
                ownerToken,
                generation);
    }

    private AuditRow lockRow(String operationId) {
        List<AuditRow> rows = jdbcTemplate.query(
                TABLE.selectByPkSql() + " FOR UPDATE",
                TABLE.rowMapper(),
                operationId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private void validateIdentity(
            AuditRow existing,
            DltRedriveCommand command,
            String checksum,
            String normalizedReason) {
        boolean same = Objects.equals(existing.sourceTopic(), command.sourceTopic())
                && existing.partition() == command.partition()
                && existing.dltOffset() == command.offset()
                && Objects.equals(existing.checksum(), checksum)
                && Objects.equals(existing.operatorId(), command.operatorId())
                && Objects.equals(existing.reason(), normalizedReason);
        if (!same) {
            throw new IllegalArgumentException("operationId is already bound to another DLT record");
        }
    }

    private String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength);
    }

    private static AuditRow mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new AuditRow(
                COL_OPERATION_ID.read(rs),
                COL_SOURCE_TOPIC.read(rs),
                COL_DLT_TOPIC.read(rs),
                COL_PARTITION_ID.read(rs),
                COL_DLT_OFFSET.read(rs),
                COL_CHECKSUM.read(rs),
                COL_OPERATOR_ID.read(rs),
                COL_REASON.read(rs),
                COL_STATUS.read(rs),
                COL_OWNER_TOKEN.read(rs),
                COL_GENERATION.read(rs),
                COL_LEASE_UNTIL.read(rs),
                COL_CREATED_AT.read(rs),
                COL_COMPLETED_AT.read(rs),
                COL_FAILED_AT.read(rs),
                COL_ERROR.read(rs));
    }

    private record AuditRow(
            String operationId,
            String sourceTopic,
            String dltTopic,
            int partition,
            long dltOffset,
            String checksum,
            String operatorId,
            String reason,
            int status,
            String ownerToken,
            long generation,
            long leaseUntil,
            long createdAt,
            long completedAt,
            long failedAt,
            String error) {
    }
}
