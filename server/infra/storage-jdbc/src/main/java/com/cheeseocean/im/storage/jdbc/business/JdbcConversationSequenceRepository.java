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
 * {@link ConversationSequenceRepository} 的 jOOQ 关系型历史库只读与下界实现。
 *
 * <p>会话序号 {@code max_seq} 的递增分配已收敛至 {@code JdbcMessageHistoryRepository#commitBatch}
 * 的历史库本地事务内；本仓储仅提供历史库序列表的只读诊断查询与 {@code min_seq} 清理下界更新。</p>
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
        JdbcSqlSupport.executeWithUpsertRetry(() -> transactionTemplate.executeWithoutResult(status ->
                dsl.insertInto(
                                IM_CONVERSATION_SEQUENCE,
                                IM_CONVERSATION_SEQUENCE.CONVERSATION_ID,
                                IM_CONVERSATION_SEQUENCE.MAX_SEQ,
                                IM_CONVERSATION_SEQUENCE.MIN_SEQ)
                        .values(conversationId, 0L, seq)
                        .onConflict(IM_CONVERSATION_SEQUENCE.CONVERSATION_ID)
                        .doUpdate()
                        .set(IM_CONVERSATION_SEQUENCE.MIN_SEQ, DSL.excluded(IM_CONVERSATION_SEQUENCE.MIN_SEQ))
                        .execute()));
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
