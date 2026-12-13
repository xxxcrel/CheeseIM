package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.ConversationSequence;
import com.cheeseocean.im.common.core.business.repository.ConversationSequenceRepository;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImConversationSequenceRecord;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_CONVERSATION_SEQUENCE;

/**
 * {@link ConversationSequenceRepository} 的 jOOQ 关系型共享实现。
 *
 * <p>{@link #allocate(String, long)} 热路径直接执行单语句 {@code UPDATE max_seq = max_seq + ?}
 * 获取排他行锁，仅冷路径首次创建会话时执行单语句原子累加 upsert，消除 MySQL InnoDB S→X 锁升级死锁。</p>
 *
 * @author xxxcrel
 */
public class JdbcConversationSequenceRepository implements ConversationSequenceRepository {

    private final DSLContext dsl;
    private final TransactionTemplate transactionTemplate;

    public JdbcConversationSequenceRepository(DSLContext dsl, TransactionTemplate transactionTemplate) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
    }

    @Override
    public long allocate(String conversationId, long size) {
        if (JdbcSqlSupport.isBlank(conversationId)) {
            throw new IllegalArgumentException("conversationId required");
        }
        if (size <= 0L) {
            throw new IllegalArgumentException("size must be positive: " + size);
        }
        return JdbcSqlSupport.executeWithUpsertRetry(() -> {
            Long start = transactionTemplate.execute(status -> {
                int updated = dsl.update(IM_CONVERSATION_SEQUENCE)
                        .set(IM_CONVERSATION_SEQUENCE.MAX_SEQ, IM_CONVERSATION_SEQUENCE.MAX_SEQ.plus(size))
                        .where(IM_CONVERSATION_SEQUENCE.CONVERSATION_ID.eq(conversationId))
                        .execute();
                if (updated == 0) {
                    dsl.insertInto(
                                    IM_CONVERSATION_SEQUENCE,
                                    IM_CONVERSATION_SEQUENCE.CONVERSATION_ID,
                                    IM_CONVERSATION_SEQUENCE.MAX_SEQ,
                                    IM_CONVERSATION_SEQUENCE.MIN_SEQ)
                            .values(conversationId, size, 0L)
                            .onConflict(IM_CONVERSATION_SEQUENCE.CONVERSATION_ID)
                            .doUpdate()
                            .set(
                                    IM_CONVERSATION_SEQUENCE.MAX_SEQ,
                                    IM_CONVERSATION_SEQUENCE.MAX_SEQ.plus(
                                            DSL.excluded(IM_CONVERSATION_SEQUENCE.MAX_SEQ)))
                            .execute();
                }
                Long after = dsl.select(IM_CONVERSATION_SEQUENCE.MAX_SEQ)
                        .from(IM_CONVERSATION_SEQUENCE)
                        .where(IM_CONVERSATION_SEQUENCE.CONVERSATION_ID.eq(conversationId))
                        .fetchOne(IM_CONVERSATION_SEQUENCE.MAX_SEQ);
                return (after == null ? size : after) - size;
            });
            return start == null ? 0L : start;
        });
    }

    @Override
    public void setMaxSeq(String conversationId, long seq) {
        if (JdbcSqlSupport.isBlank(conversationId)) {
            return;
        }
        if (seq < 0L) {
            throw new IllegalArgumentException("maxSeq must not be negative: " + seq);
        }
        dsl.insertInto(
                        IM_CONVERSATION_SEQUENCE,
                        IM_CONVERSATION_SEQUENCE.CONVERSATION_ID,
                        IM_CONVERSATION_SEQUENCE.MAX_SEQ,
                        IM_CONVERSATION_SEQUENCE.MIN_SEQ)
                .values(conversationId, seq, 0L)
                .onConflict(IM_CONVERSATION_SEQUENCE.CONVERSATION_ID)
                .doUpdate()
                .set(IM_CONVERSATION_SEQUENCE.MAX_SEQ, DSL.excluded(IM_CONVERSATION_SEQUENCE.MAX_SEQ))
                .execute();
    }

    @Override
    public long getMaxSeq(String conversationId) {
        ConversationSequence range = find(conversationId);
        return range == null ? 0L : range.getMaxSeq();
    }

    @Override
    public Map<String, Long> getMaxSeqBatch(List<String> conversationIds) {
        List<String> validIds = JdbcSqlSupport.distinctNonBlank(conversationIds);
        if (validIds.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> result = new LinkedHashMap<>(validIds.size());
        for (List<String> chunk : JdbcSqlSupport.chunked(validIds)) {
            dsl.select(IM_CONVERSATION_SEQUENCE.CONVERSATION_ID, IM_CONVERSATION_SEQUENCE.MAX_SEQ)
                    .from(IM_CONVERSATION_SEQUENCE)
                    .where(IM_CONVERSATION_SEQUENCE.CONVERSATION_ID.in(chunk))
                    .and(IM_CONVERSATION_SEQUENCE.MAX_SEQ.gt(0L))
                    .fetch()
                    .forEach(r -> result.put(
                            r.get(IM_CONVERSATION_SEQUENCE.CONVERSATION_ID),
                            JooqSupport.longOrZero(r.get(IM_CONVERSATION_SEQUENCE.MAX_SEQ))));
        }
        return result;
    }

    @Override
    public void setMinSeq(String conversationId, long seq) {
        if (JdbcSqlSupport.isBlank(conversationId)) {
            return;
        }
        if (seq < 0L) {
            throw new IllegalArgumentException("minSeq must not be negative: " + seq);
        }
        dsl.insertInto(
                        IM_CONVERSATION_SEQUENCE,
                        IM_CONVERSATION_SEQUENCE.CONVERSATION_ID,
                        IM_CONVERSATION_SEQUENCE.MAX_SEQ,
                        IM_CONVERSATION_SEQUENCE.MIN_SEQ)
                .values(conversationId, 0L, seq)
                .onConflict(IM_CONVERSATION_SEQUENCE.CONVERSATION_ID)
                .doUpdate()
                .set(IM_CONVERSATION_SEQUENCE.MIN_SEQ, DSL.excluded(IM_CONVERSATION_SEQUENCE.MIN_SEQ))
                .execute();
    }

    @Override
    public long getMinSeq(String conversationId) {
        ConversationSequence range = find(conversationId);
        return range == null ? 0L : range.getMinSeq();
    }

    @Override
    public ConversationSequence find(String conversationId) {
        if (JdbcSqlSupport.isBlank(conversationId)) {
            return null;
        }
        ImConversationSequenceRecord rec = dsl.selectFrom(IM_CONVERSATION_SEQUENCE)
                .where(IM_CONVERSATION_SEQUENCE.CONVERSATION_ID.eq(conversationId))
                .fetchOne();
        if (rec == null) {
            return null;
        }
        ConversationSequence sequence = new ConversationSequence();
        sequence.setConversationId(rec.getConversationId());
        sequence.setMaxSeq(JooqSupport.longOrZero(rec.getMaxSeq()));
        sequence.setMinSeq(JooqSupport.longOrZero(rec.getMinSeq()));
        return sequence;
    }
}
