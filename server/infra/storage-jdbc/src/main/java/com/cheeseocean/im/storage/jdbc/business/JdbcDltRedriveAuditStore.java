package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.enums.DltRedriveStatus;
import com.cheeseocean.im.common.core.queue.dlt.DltRedriveAuditStore;
import com.cheeseocean.im.common.core.queue.dlt.DltRedriveCommand;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;

/**
 * {@link DltRedriveAuditStore} 的关系型共享 JDBC 实现。
 *
 * <p>通过单行 {@code FOR UPDATE} 事务实现 operationId 身份绑定校验、租约抢占、generation 围栏与终态不可变性。</p>
 *
 * @author xxxcrel
 */
public class JdbcDltRedriveAuditStore implements DltRedriveAuditStore {

    private static final int MAX_ERROR_LENGTH = 512;

    private static final String SELECT_COLUMNS = """
            SELECT operation_id, source_topic, dlt_topic, partition_id, dlt_offset,
                   checksum, operator_id, reason, status, owner_token, generation,
                   lease_until, created_at, completed_at, failed_at, error
            FROM im_dlt_redrive_audit
            """;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final SqlDialect dialect;
    private final RowMapper<AuditRow> rowMapper;

    public JdbcDltRedriveAuditStore(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        this.rowMapper = this::mapRow;
    }

    @Override
    public Claim claim(
            DltRedriveCommand command,
            String checksum,
            String ownerToken,
            long nowMillis,
            long leaseMillis) {
        return transactionTemplate.execute(status -> {
            AuditRow existing = lockRow(command.operationId());
            if (existing == null) {
                long leaseUntil = nowMillis + leaseMillis;
                int inserted = jdbcTemplate.update(
                        dialect.insertDltAuditIgnoreSql(),
                        command.operationId(),
                        command.sourceTopic(),
                        command.sourceTopic() + ".DLT",
                        command.partition(),
                        command.offset(),
                        checksum,
                        command.operatorId(),
                        command.reason(),
                        DltRedriveStatus.PROCESSING.getCode(),
                        ownerToken,
                        1L,
                        leaseUntil,
                        nowMillis,
                        0L,
                        0L,
                        "");
                if (inserted == 1) {
                    return new Claim(ClaimStatus.ACQUIRED, 1L, leaseUntil);
                }
                // 并发首次插入被对端抢先，重新加锁读取现有记录并校验身份。
                existing = lockRow(command.operationId());
                if (existing == null) {
                    throw new IllegalStateException("DLT redrive claim returned no state: " + command.operationId());
                }
            }

            validateIdentity(existing, command, checksum);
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
        });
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
                truncate(error, MAX_ERROR_LENGTH),
                operationId,
                DltRedriveStatus.PROCESSING.getCode(),
                ownerToken,
                generation);
    }

    private AuditRow lockRow(String operationId) {
        List<AuditRow> rows = jdbcTemplate.query(
                SELECT_COLUMNS + "WHERE operation_id = ? FOR UPDATE",
                rowMapper,
                operationId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private void validateIdentity(AuditRow existing, DltRedriveCommand command, String checksum) {
        boolean same = Objects.equals(existing.sourceTopic(), command.sourceTopic())
                && existing.partition() == command.partition()
                && existing.dltOffset() == command.offset()
                && Objects.equals(existing.checksum(), checksum)
                && Objects.equals(existing.operatorId(), command.operatorId())
                && Objects.equals(existing.reason(), command.reason());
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

    private AuditRow mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new AuditRow(
                rs.getString("operation_id"),
                rs.getString("source_topic"),
                rs.getInt("partition_id"),
                rs.getLong("dlt_offset"),
                rs.getString("checksum"),
                rs.getString("operator_id"),
                rs.getString("reason"),
                rs.getInt("status"),
                rs.getLong("generation"),
                rs.getLong("lease_until"));
    }

    private record AuditRow(
            String operationId,
            String sourceTopic,
            int partition,
            long dltOffset,
            String checksum,
            String operatorId,
            String reason,
            int status,
            long generation,
            long leaseUntil) {
    }
}
