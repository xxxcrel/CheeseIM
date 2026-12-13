package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.core.store.fanout.GroupFanoutJobStatus;
import com.cheeseocean.im.common.core.store.fanout.GroupFanoutJobStore;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImGroupFanoutJobRecord;
import org.jooq.DSLContext;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_GROUP_FANOUT_JOB;

/**
 * {@link GroupFanoutJobStore} 的 jOOQ 关系型共享实现。
 *
 * <p>新任务抢占采用「先直接 INSERT，主键冲突后再对已存在行加 {@code FOR UPDATE} 接管」策略，
 * 避免 MySQL InnoDB 对不存在主键执行 {@code FOR UPDATE} 产生 supremum 间隙锁死锁。</p>
 *
 * @author xxxcrel
 */
public class JdbcGroupFanoutJobStore implements GroupFanoutJobStore {

    private static final int DEFAULT_DELETE_BATCH = 500;

    private final DSLContext dsl;
    private final TransactionTemplate transactionTemplate;
    private final long completedRetentionMillis;

    public JdbcGroupFanoutJobStore(
            DSLContext dsl,
            TransactionTemplate transactionTemplate,
            long completedRetentionSeconds) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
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
        // 使用 insertIgnore 替代捕获 DuplicateKeyException，防止在外层 PostgreSQL 事务中被 23505 污染为 25P02。
        int inserted = JooqSupport.insertIgnore(
                        dsl,
                        dsl.insertInto(
                                        IM_GROUP_FANOUT_JOB,
                                        IM_GROUP_FANOUT_JOB.JOB_ID,
                                        IM_GROUP_FANOUT_JOB.STATUS,
                                        IM_GROUP_FANOUT_JOB.OWNER_TOKEN,
                                        IM_GROUP_FANOUT_JOB.GENERATION,
                                        IM_GROUP_FANOUT_JOB.LEASE_UNTIL,
                                        IM_GROUP_FANOUT_JOB.MEMBERSHIP_VERSION,
                                        IM_GROUP_FANOUT_JOB.JOINED_VERSION,
                                        IM_GROUP_FANOUT_JOB.CURSOR_USER_ID,
                                        IM_GROUP_FANOUT_JOB.CURSOR_EPOCH_ID,
                                        IM_GROUP_FANOUT_JOB.COMPLETED_AT,
                                        IM_GROUP_FANOUT_JOB.EXPIRE_AT)
                                .values(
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
                                        0L),
                        IM_GROUP_FANOUT_JOB.JOB_ID)
                .execute();
        if (inserted > 0) {
            return new Claim(
                    ClaimStatus.ACQUIRED,
                    1L,
                    leaseUntil,
                    membershipVersion,
                    Long.MIN_VALUE,
                    "",
                    "");
        }

        return JdbcSqlSupport.executeWithDeadlockRetry(() ->
                transactionTemplate.execute(status -> {
                    ImGroupFanoutJobRecord existing = dsl.selectFrom(IM_GROUP_FANOUT_JOB)
                            .where(IM_GROUP_FANOUT_JOB.JOB_ID.eq(jobId))
                            .forUpdate()
                            .fetchOne();
                    if (existing == null) {
                        throw new IllegalStateException("Group fanout claim returned no state: " + jobId);
                    }
                    if (JooqSupport.intOrZero(existing.getStatus()) == GroupFanoutJobStatus.COMPLETED.getCode()) {
                        return toClaim(ClaimStatus.COMPLETED, existing);
                    }
                    boolean sameOwner = Objects.equals(existing.getOwnerToken(), ownerToken);
                    if (!sameOwner && JooqSupport.longOrZero(existing.getLeaseUntil()) > nowMillis) {
                        return toClaim(ClaimStatus.BUSY, existing);
                    }

                    long nextGeneration = JooqSupport.longOrZero(existing.getGeneration()) + 1L;
                    long nextLeaseUntil = nowMillis + leaseMillis;
                    dsl.update(IM_GROUP_FANOUT_JOB)
                            .set(IM_GROUP_FANOUT_JOB.STATUS, GroupFanoutJobStatus.PROCESSING.getCode())
                            .set(IM_GROUP_FANOUT_JOB.OWNER_TOKEN, ownerToken)
                            .set(IM_GROUP_FANOUT_JOB.LEASE_UNTIL, nextLeaseUntil)
                            .set(IM_GROUP_FANOUT_JOB.GENERATION, nextGeneration)
                            .where(IM_GROUP_FANOUT_JOB.JOB_ID.eq(jobId))
                            .execute();
                    return new Claim(
                            ClaimStatus.ACQUIRED,
                            nextGeneration,
                            nextLeaseUntil,
                            JooqSupport.longOrZero(existing.getMembershipVersion()),
                            JooqSupport.longOrZero(existing.getJoinedVersion()),
                            existing.getCursorUserId(),
                            existing.getCursorEpochId());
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
        return dsl.update(IM_GROUP_FANOUT_JOB)
                .set(IM_GROUP_FANOUT_JOB.JOINED_VERSION, joinedVersion)
                .set(IM_GROUP_FANOUT_JOB.CURSOR_USER_ID, userId == null ? "" : userId)
                .set(IM_GROUP_FANOUT_JOB.CURSOR_EPOCH_ID, epochId == null ? "" : epochId)
                .set(IM_GROUP_FANOUT_JOB.LEASE_UNTIL, leaseUntil)
                .where(IM_GROUP_FANOUT_JOB.JOB_ID.eq(jobId))
                .and(IM_GROUP_FANOUT_JOB.STATUS.eq(GroupFanoutJobStatus.PROCESSING.getCode()))
                .and(IM_GROUP_FANOUT_JOB.OWNER_TOKEN.eq(ownerToken))
                .and(IM_GROUP_FANOUT_JOB.GENERATION.eq(generation))
                .execute() == 1;
    }

    @Override
    public boolean complete(String jobId, String ownerToken, long generation, long completedAt) {
        return dsl.update(IM_GROUP_FANOUT_JOB)
                .set(IM_GROUP_FANOUT_JOB.STATUS, GroupFanoutJobStatus.COMPLETED.getCode())
                .set(IM_GROUP_FANOUT_JOB.OWNER_TOKEN, "")
                .set(IM_GROUP_FANOUT_JOB.LEASE_UNTIL, 0L)
                .set(IM_GROUP_FANOUT_JOB.COMPLETED_AT, completedAt)
                .set(IM_GROUP_FANOUT_JOB.EXPIRE_AT, completedAt + completedRetentionMillis)
                .where(IM_GROUP_FANOUT_JOB.JOB_ID.eq(jobId))
                .and(IM_GROUP_FANOUT_JOB.STATUS.eq(GroupFanoutJobStatus.PROCESSING.getCode()))
                .and(IM_GROUP_FANOUT_JOB.OWNER_TOKEN.eq(ownerToken))
                .and(IM_GROUP_FANOUT_JOB.GENERATION.eq(generation))
                .execute() == 1;
    }

    @Override
    public void release(String jobId, String ownerToken, long generation) {
        dsl.update(IM_GROUP_FANOUT_JOB)
                .set(IM_GROUP_FANOUT_JOB.OWNER_TOKEN, "")
                .set(IM_GROUP_FANOUT_JOB.LEASE_UNTIL, 0L)
                .where(IM_GROUP_FANOUT_JOB.JOB_ID.eq(jobId))
                .and(IM_GROUP_FANOUT_JOB.STATUS.eq(GroupFanoutJobStatus.PROCESSING.getCode()))
                .and(IM_GROUP_FANOUT_JOB.OWNER_TOKEN.eq(ownerToken))
                .and(IM_GROUP_FANOUT_JOB.GENERATION.eq(generation))
                .execute();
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
            List<String> jobIds = new ArrayList<>(dsl.select(IM_GROUP_FANOUT_JOB.JOB_ID)
                    .from(IM_GROUP_FANOUT_JOB)
                    .where(IM_GROUP_FANOUT_JOB.STATUS.eq(GroupFanoutJobStatus.COMPLETED.getCode()))
                    .and(IM_GROUP_FANOUT_JOB.EXPIRE_AT.gt(0L))
                    .and(IM_GROUP_FANOUT_JOB.EXPIRE_AT.le(nowMillis))
                    .orderBy(IM_GROUP_FANOUT_JOB.EXPIRE_AT.asc())
                    .limit(limit)
                    .forUpdate()
                    .skipLocked()
                    .fetch(IM_GROUP_FANOUT_JOB.JOB_ID));
            if (jobIds.isEmpty()) {
                return 0;
            }
            jobIds.sort(String::compareTo);
            int removed = 0;
            for (List<String> chunk : JdbcSqlSupport.chunked(jobIds)) {
                removed += dsl.deleteFrom(IM_GROUP_FANOUT_JOB)
                        .where(IM_GROUP_FANOUT_JOB.JOB_ID.in(chunk))
                        .execute();
            }
            return removed;
        });
        return deleted == null ? 0 : deleted;
    }

    private static Claim toClaim(ClaimStatus status, ImGroupFanoutJobRecord row) {
        return new Claim(
                status,
                JooqSupport.longOrZero(row.getGeneration()),
                JooqSupport.longOrZero(row.getLeaseUntil()),
                JooqSupport.longOrZero(row.getMembershipVersion()),
                JooqSupport.longOrZero(row.getJoinedVersion()),
                row.getCursorUserId(),
                row.getCursorEpochId());
    }
}
