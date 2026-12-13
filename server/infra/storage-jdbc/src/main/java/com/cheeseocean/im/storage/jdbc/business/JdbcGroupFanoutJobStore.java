package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.core.store.fanout.GroupFanoutJobStatus;
import com.cheeseocean.im.common.core.store.fanout.GroupFanoutJobStore;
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
 * {@link GroupFanoutJobStore} 的关系型共享 JDBC 实现。
 *
 * <p>新任务抢占采用「先直接 INSERT，主键冲突后再对已存在行加 {@code FOR UPDATE} 接管」策略，
 * 避免 MySQL InnoDB 对不存在主键执行 {@code FOR UPDATE} 产生 supremum 间隙锁死锁。</p>
 *
 * @author xxxcrel
 */
public class JdbcGroupFanoutJobStore implements GroupFanoutJobStore {

    private static final int DEFAULT_DELETE_BATCH = 500;

    private static final Column<JobRow, String> COL_JOB_ID = Column.string("job_id", JobRow::jobId);
    private static final Column<JobRow, Integer> COL_STATUS = Column.int32("status", JobRow::status);
    private static final Column<JobRow, String> COL_OWNER_TOKEN = Column.string("owner_token", JobRow::ownerToken);
    private static final Column<JobRow, Long> COL_GENERATION = Column.int64("generation", JobRow::generation);
    private static final Column<JobRow, Long> COL_LEASE_UNTIL = Column.int64("lease_until", JobRow::leaseUntil);
    private static final Column<JobRow, Long> COL_MEMBERSHIP_VERSION =
            Column.int64("membership_version", JobRow::membershipVersion);
    private static final Column<JobRow, Long> COL_JOINED_VERSION =
            Column.int64("joined_version", JobRow::joinedVersion);
    private static final Column<JobRow, String> COL_CURSOR_USER_ID =
            Column.string("cursor_user_id", JobRow::cursorUserId);
    private static final Column<JobRow, String> COL_CURSOR_EPOCH_ID =
            Column.string("cursor_epoch_id", JobRow::cursorEpochId);
    private static final Column<JobRow, Long> COL_COMPLETED_AT = Column.int64("completed_at", JobRow::completedAt);
    private static final Column<JobRow, Long> COL_EXPIRE_AT = Column.int64("expire_at", JobRow::expireAt);

    private static final TableSpec<JobRow> TABLE = TableSpec.<JobRow>builder("im_group_fanout_job")
            .pk(COL_JOB_ID)
            .column(COL_STATUS)
            .column(COL_OWNER_TOKEN)
            .column(COL_GENERATION)
            .column(COL_LEASE_UNTIL)
            .column(COL_MEMBERSHIP_VERSION)
            .column(COL_JOINED_VERSION)
            .column(COL_CURSOR_USER_ID)
            .column(COL_CURSOR_EPOCH_ID)
            .column(COL_COMPLETED_AT)
            .column(COL_EXPIRE_AT)
            .rowMapper(JdbcGroupFanoutJobStore::mapRow)
            .build();

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final SqlDialect dialect;
    private final long completedRetentionMillis;

    public JdbcGroupFanoutJobStore(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            SqlDialect dialect,
            long completedRetentionSeconds) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        this.completedRetentionMillis = Math.max(604_800L, completedRetentionSeconds) * 1_000L;
    }

    @Override
    public Claim claim(
            String jobId,
            long membershipVersion,
            String ownerToken,
            long nowMillis,
            long leaseMillis) {
        if (JdbcSqlSupport.isBlank(jobId)) {
            throw new IllegalArgumentException("jobId required");
        }
        if (JdbcSqlSupport.isBlank(ownerToken)) {
            throw new IllegalArgumentException("ownerToken required");
        }
        if (leaseMillis <= 0L) {
            throw new IllegalArgumentException("leaseMillis must be positive: " + leaseMillis);
        }
        long leaseUntil = nowMillis + leaseMillis;
        try {
            JobRow initial = new JobRow(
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
            jdbcTemplate.update(TABLE.insertSql(), TABLE.setter(initial));
            return new Claim(
                    ClaimStatus.ACQUIRED,
                    1L,
                    leaseUntil,
                    membershipVersion,
                    Long.MIN_VALUE,
                    "",
                    "");
        } catch (DuplicateKeyException ignored) {
            // 已存在记录：在独立事务中对确定存在的行加记录锁，杜绝间隙锁死锁。
        }

        return JdbcSqlSupport.executeWithDeadlockRetry(() ->
                transactionTemplate.execute(status -> {
                    JobRow existing = lockRow(jobId);
                    if (existing == null) {
                        throw new IllegalStateException("Group fanout claim returned no state: " + jobId);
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
                }));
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
     * 按主键顺序有界批量清理已过保留期的已完成任务记录（替代 Mongo TTL 索引）。
     */
    public int deleteExpiredCompleted(long nowMillis) {
        return deleteExpiredCompleted(nowMillis, DEFAULT_DELETE_BATCH);
    }

    public int deleteExpiredCompleted(long nowMillis, int batchLimit) {
        int limit = Math.max(1, batchLimit);
        Integer deleted = transactionTemplate.execute(status -> {
            List<String> jobIds = jdbcTemplate.query(
                    "SELECT job_id FROM im_group_fanout_job "
                            + "WHERE status = ? AND expire_at > 0 AND expire_at <= ? "
                            + "ORDER BY job_id ASC LIMIT ? " + dialect.forUpdateSkipLocked(),
                    (rs, rowNum) -> rs.getString(1),
                    GroupFanoutJobStatus.COMPLETED.getCode(),
                    nowMillis,
                    limit);
            if (jobIds.isEmpty()) {
                return 0;
            }
            int removed = 0;
            for (List<String> chunk : JdbcSqlSupport.chunked(jobIds)) {
                String sql = "DELETE FROM im_group_fanout_job WHERE job_id IN ("
                        + JdbcSqlSupport.placeholders(chunk.size()) + ")";
                removed += jdbcTemplate.update(sql, chunk.toArray());
            }
            return removed;
        });
        return deleted == null ? 0 : deleted;
    }

    private JobRow lockRow(String jobId) {
        List<JobRow> rows = jdbcTemplate.query(TABLE.selectByPkSql() + " FOR UPDATE", TABLE.rowMapper(), jobId);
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

    private static JobRow mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new JobRow(
                COL_JOB_ID.read(rs),
                COL_STATUS.read(rs),
                COL_OWNER_TOKEN.read(rs),
                COL_GENERATION.read(rs),
                COL_LEASE_UNTIL.read(rs),
                COL_MEMBERSHIP_VERSION.read(rs),
                COL_JOINED_VERSION.read(rs),
                COL_CURSOR_USER_ID.read(rs),
                COL_CURSOR_EPOCH_ID.read(rs),
                COL_COMPLETED_AT.read(rs),
                COL_EXPIRE_AT.read(rs));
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
            String cursorEpochId,
            long completedAt,
            long expireAt) {
    }
}
