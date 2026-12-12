package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.core.store.fanout.GroupFanoutJobStatus;
import com.cheeseocean.im.common.core.store.fanout.GroupFanoutJobStore;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;

/**
 * {@link GroupFanoutJobStore} 的关系型共享 JDBC 实现。
 *
 * <p>基于单行 {@code FOR UPDATE} 事务实现租约抢占、同 owner 续约、过期接管、generation 围栏与终态保护。</p>
 *
 * @author xxxcrel
 */
public class JdbcGroupFanoutJobStore implements GroupFanoutJobStore {

    private static final String SELECT_COLUMNS = """
            SELECT job_id, status, owner_token, generation, lease_until,
                   membership_version, joined_version, cursor_user_id, cursor_epoch_id
            FROM im_group_fanout_job
            """;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final SqlDialect dialect;
    private final long completedRetentionMillis;
    private final RowMapper<JobRow> rowMapper;

    public JdbcGroupFanoutJobStore(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            SqlDialect dialect,
            long completedRetentionSeconds) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        this.completedRetentionMillis = Math.max(604_800L, completedRetentionSeconds) * 1_000L;
        this.rowMapper = this::mapRow;
    }

    @Override
    public Claim claim(
            String jobId,
            long membershipVersion,
            String ownerToken,
            long nowMillis,
            long leaseMillis) {
        return transactionTemplate.execute(status -> {
            JobRow existing = lockRow(jobId);
            if (existing == null) {
                long leaseUntil = nowMillis + leaseMillis;
                int inserted = jdbcTemplate.update(
                        dialect.insertGroupFanoutJobIgnoreSql(),
                        jobId,
                        GroupFanoutJobStatus.PROCESSING.getCode(),
                        ownerToken,
                        1L,
                        leaseUntil,
                        membershipVersion,
                        Long.MIN_VALUE,
                        "",
                        "",
                        0L,
                        0L);
                if (inserted == 1) {
                    return new Claim(
                            ClaimStatus.ACQUIRED,
                            1L,
                            leaseUntil,
                            membershipVersion,
                            Long.MIN_VALUE,
                            "",
                            "");
                }
                existing = lockRow(jobId);
                if (existing == null) {
                    throw new IllegalStateException("Group fanout claim returned no state: " + jobId);
                }
            }

            if (existing.status() == GroupFanoutJobStatus.COMPLETED.getCode()) {
                return toClaim(ClaimStatus.COMPLETED, existing);
            }
            boolean sameOwner = Objects.equals(existing.ownerToken(), ownerToken);
            if (!sameOwner && existing.leaseUntil() > nowMillis) {
                return toClaim(ClaimStatus.BUSY, existing);
            }

            long nextGeneration = existing.generation() + 1L;
            long nextLeaseUntil = nowMillis + leaseMillis;
            jdbcTemplate.update(
                    """
                    UPDATE im_group_fanout_job
                    SET status = ?, owner_token = ?, lease_until = ?, generation = ?
                    WHERE job_id = ?
                    """,
                    GroupFanoutJobStatus.PROCESSING.getCode(),
                    ownerToken,
                    nextLeaseUntil,
                    nextGeneration,
                    jobId);
            return new Claim(
                    ClaimStatus.ACQUIRED,
                    nextGeneration,
                    nextLeaseUntil,
                    existing.membershipVersion(),
                    existing.joinedVersion(),
                    existing.cursorUserId(),
                    existing.cursorEpochId());
        });
    }

    @Override
    public boolean checkpoint(
            String jobId,
            String ownerToken,
            long generation,
            long joinedVersion,
            String userId,
            String epochId,
            long leaseUntil) {
        return jdbcTemplate.update(
                """
                UPDATE im_group_fanout_job
                SET joined_version = ?, cursor_user_id = ?, cursor_epoch_id = ?, lease_until = ?
                WHERE job_id = ? AND status = ? AND owner_token = ? AND generation = ?
                """,
                joinedVersion,
                userId == null ? "" : userId,
                epochId == null ? "" : epochId,
                leaseUntil,
                jobId,
                GroupFanoutJobStatus.PROCESSING.getCode(),
                ownerToken,
                generation) == 1;
    }

    @Override
    public boolean complete(String jobId, String ownerToken, long generation, long completedAt) {
        return jdbcTemplate.update(
                """
                UPDATE im_group_fanout_job
                SET status = ?, owner_token = '', lease_until = 0, completed_at = ?, expire_at = ?
                WHERE job_id = ? AND status = ? AND owner_token = ? AND generation = ?
                """,
                GroupFanoutJobStatus.COMPLETED.getCode(),
                completedAt,
                completedAt + completedRetentionMillis,
                jobId,
                GroupFanoutJobStatus.PROCESSING.getCode(),
                ownerToken,
                generation) == 1;
    }

    @Override
    public void release(String jobId, String ownerToken, long generation) {
        jdbcTemplate.update(
                """
                UPDATE im_group_fanout_job
                SET owner_token = '', lease_until = 0
                WHERE job_id = ? AND status = ? AND owner_token = ? AND generation = ?
                """,
                jobId,
                GroupFanoutJobStatus.PROCESSING.getCode(),
                ownerToken,
                generation);
    }

    /**
     * 清理已过保留期的已完成任务记录（替代 Mongo TTL 索引）。
     */
    public int deleteExpiredCompleted(long nowMillis) {
        return jdbcTemplate.update(
                "DELETE FROM im_group_fanout_job WHERE status = ? AND expire_at > 0 AND expire_at <= ?",
                GroupFanoutJobStatus.COMPLETED.getCode(),
                nowMillis);
    }

    private JobRow lockRow(String jobId) {
        List<JobRow> rows = jdbcTemplate.query(SELECT_COLUMNS + "WHERE job_id = ? FOR UPDATE", rowMapper, jobId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Claim toClaim(ClaimStatus status, JobRow row) {
        return new Claim(
                status,
                row.generation(),
                row.leaseUntil(),
                row.membershipVersion(),
                row.joinedVersion(),
                row.cursorUserId(),
                row.cursorEpochId());
    }

    private JobRow mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new JobRow(
                rs.getString("job_id"),
                rs.getInt("status"),
                rs.getString("owner_token"),
                rs.getLong("generation"),
                rs.getLong("lease_until"),
                rs.getLong("membership_version"),
                rs.getLong("joined_version"),
                rs.getString("cursor_user_id"),
                rs.getString("cursor_epoch_id"));
    }

    private record JobRow(
            String jobId,
            int status,
            String ownerToken,
            long generation,
            long leaseUntil,
            long membershipVersion,
            long joinedVersion,
            String cursorUserId,
            String cursorEpochId) {
    }
}
