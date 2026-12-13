package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.enums.DltRedriveStatus;
import com.cheeseocean.im.common.core.queue.dlt.DltRedriveAuditStore;
import com.cheeseocean.im.common.core.queue.dlt.DltRedriveCommand;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImDltRedriveAuditRecord;
import org.jooq.DSLContext;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Objects;

import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_DLT_REDRIVE_AUDIT;

/**
 * {@link DltRedriveAuditStore} 的 jOOQ 关系型共享实现。
 *
 * <p>采用先直接 INSERT、主键冲突后再对已存在行加 {@code FOR UPDATE} 校验身份与接管租约，
 * 避免间隙锁死锁；并对 {@code reason} 统一按列宽归一化，防止重试身份比对漂移。</p>
 *
 * @author xxxcrel
 */
public class JdbcDltRedriveAuditStore implements DltRedriveAuditStore {

    private static final int MAX_TEXT_LENGTH = 512;

    private final DSLContext dsl;
    private final TransactionTemplate transactionTemplate;

    public JdbcDltRedriveAuditStore(DSLContext dsl, TransactionTemplate transactionTemplate) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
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
        // 使用 insertIgnore 替代捕获 DuplicateKeyException，防止在外层 PostgreSQL 事务中被 23505 污染为 25P02。
        int inserted = JooqSupport.insertIgnore(
                        dsl,
                        dsl.insertInto(
                                        IM_DLT_REDRIVE_AUDIT,
                                        IM_DLT_REDRIVE_AUDIT.OPERATION_ID,
                                        IM_DLT_REDRIVE_AUDIT.SOURCE_TOPIC,
                                        IM_DLT_REDRIVE_AUDIT.DLT_TOPIC,
                                        IM_DLT_REDRIVE_AUDIT.PARTITION_ID,
                                        IM_DLT_REDRIVE_AUDIT.DLT_OFFSET,
                                        IM_DLT_REDRIVE_AUDIT.CHECKSUM,
                                        IM_DLT_REDRIVE_AUDIT.OPERATOR_ID,
                                        IM_DLT_REDRIVE_AUDIT.REASON,
                                        IM_DLT_REDRIVE_AUDIT.STATUS,
                                        IM_DLT_REDRIVE_AUDIT.OWNER_TOKEN,
                                        IM_DLT_REDRIVE_AUDIT.GENERATION,
                                        IM_DLT_REDRIVE_AUDIT.LEASE_UNTIL,
                                        IM_DLT_REDRIVE_AUDIT.CREATED_AT,
                                        IM_DLT_REDRIVE_AUDIT.COMPLETED_AT,
                                        IM_DLT_REDRIVE_AUDIT.FAILED_AT,
                                        IM_DLT_REDRIVE_AUDIT.ERROR)
                                .values(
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
                                        ""),
                        IM_DLT_REDRIVE_AUDIT.OPERATION_ID)
                .execute();
        if (inserted > 0) {
            return new Claim(ClaimStatus.ACQUIRED, 1L, leaseUntil);
        }

        return JdbcSqlSupport.executeWithDeadlockRetry(() ->
                transactionTemplate.execute(status -> {
                    ImDltRedriveAuditRecord existing = dsl.selectFrom(IM_DLT_REDRIVE_AUDIT)
                            .where(IM_DLT_REDRIVE_AUDIT.OPERATION_ID.eq(command.operationId()))
                            .forUpdate()
                            .fetchOne();
                    if (existing == null) {
                        throw new IllegalStateException("DLT redrive claim returned no state: " + command.operationId());
                    }
                    validateIdentity(existing, command, checksum, normalizedReason);
                    if (JooqSupport.intOrZero(existing.getStatus()) == DltRedriveStatus.COMPLETED.getCode()) {
                        return new Claim(ClaimStatus.COMPLETED, JooqSupport.longOrZero(existing.getGeneration()), 0L);
                    }
                    long existingLeaseUntil = JooqSupport.longOrZero(existing.getLeaseUntil());
                    if (existingLeaseUntil > nowMillis) {
                        return new Claim(
                                ClaimStatus.BUSY,
                                JooqSupport.longOrZero(existing.getGeneration()),
                                existingLeaseUntil);
                    }

                    long nextGeneration = JooqSupport.longOrZero(existing.getGeneration()) + 1L;
                    long nextLeaseUntil = nowMillis + leaseMillis;
                    dsl.update(IM_DLT_REDRIVE_AUDIT)
                            .set(IM_DLT_REDRIVE_AUDIT.STATUS, DltRedriveStatus.PROCESSING.getCode())
                            .set(IM_DLT_REDRIVE_AUDIT.OWNER_TOKEN, ownerToken)
                            .set(IM_DLT_REDRIVE_AUDIT.LEASE_UNTIL, nextLeaseUntil)
                            .set(IM_DLT_REDRIVE_AUDIT.GENERATION, nextGeneration)
                            .set(IM_DLT_REDRIVE_AUDIT.ERROR, "")
                            .where(IM_DLT_REDRIVE_AUDIT.OPERATION_ID.eq(command.operationId()))
                            .execute();
                    return new Claim(ClaimStatus.ACQUIRED, nextGeneration, nextLeaseUntil);
                }));
    }

    @Override
    public boolean complete(String operationId, String ownerToken, long generation, long completedAt) {
        return dsl.update(IM_DLT_REDRIVE_AUDIT)
                .set(IM_DLT_REDRIVE_AUDIT.STATUS, DltRedriveStatus.COMPLETED.getCode())
                .set(IM_DLT_REDRIVE_AUDIT.OWNER_TOKEN, "")
                .set(IM_DLT_REDRIVE_AUDIT.LEASE_UNTIL, 0L)
                .set(IM_DLT_REDRIVE_AUDIT.COMPLETED_AT, completedAt)
                .where(IM_DLT_REDRIVE_AUDIT.OPERATION_ID.eq(operationId))
                .and(IM_DLT_REDRIVE_AUDIT.STATUS.eq(DltRedriveStatus.PROCESSING.getCode()))
                .and(IM_DLT_REDRIVE_AUDIT.OWNER_TOKEN.eq(ownerToken))
                .and(IM_DLT_REDRIVE_AUDIT.GENERATION.eq(generation))
                .execute() == 1;
    }

    @Override
    public void fail(String operationId, String ownerToken, long generation, long failedAt, String error) {
        dsl.update(IM_DLT_REDRIVE_AUDIT)
                .set(IM_DLT_REDRIVE_AUDIT.STATUS, DltRedriveStatus.FAILED.getCode())
                .set(IM_DLT_REDRIVE_AUDIT.OWNER_TOKEN, "")
                .set(IM_DLT_REDRIVE_AUDIT.LEASE_UNTIL, 0L)
                .set(IM_DLT_REDRIVE_AUDIT.FAILED_AT, failedAt)
                .set(IM_DLT_REDRIVE_AUDIT.ERROR, truncate(error, MAX_TEXT_LENGTH))
                .where(IM_DLT_REDRIVE_AUDIT.OPERATION_ID.eq(operationId))
                .and(IM_DLT_REDRIVE_AUDIT.STATUS.eq(DltRedriveStatus.PROCESSING.getCode()))
                .and(IM_DLT_REDRIVE_AUDIT.OWNER_TOKEN.eq(ownerToken))
                .and(IM_DLT_REDRIVE_AUDIT.GENERATION.eq(generation))
                .execute();
    }

    private static void validateIdentity(
            ImDltRedriveAuditRecord existing,
            DltRedriveCommand command,
            String checksum,
            String normalizedReason) {
        boolean same = Objects.equals(existing.getSourceTopic(), command.sourceTopic())
                && JooqSupport.intOrZero(existing.getPartitionId()) == command.partition()
                && JooqSupport.longOrZero(existing.getDltOffset()) == command.offset()
                && Objects.equals(existing.getChecksum(), checksum)
                && Objects.equals(existing.getOperatorId(), command.operatorId())
                && Objects.equals(existing.getReason(), normalizedReason);
        if (!same) {
            throw new IllegalArgumentException("operationId is already bound to another DLT record");
        }
    }

    private static String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength);
    }
}
