package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.ConversationSequence;
import com.cheeseocean.im.common.core.business.repository.ConversationSequenceRepository;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import com.cheeseocean.im.storage.jdbc.table.Column;
import com.cheeseocean.im.storage.jdbc.table.TableSpec;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * {@link ConversationSequenceRepository} 的关系型共享 JDBC 实现。
 *
 * <p>{@link #allocate(String, long)} 热路径直接执行单语句 {@code UPDATE max_seq = max_seq + ?}
 * 获取排他行锁，仅冷路径首次创建会话时执行方言原子累加 upsert，消除 MySQL InnoDB S→X 锁升级死锁。</p>
 *
 * @author xxxcrel
 */
public class JdbcConversationSequenceRepository implements ConversationSequenceRepository {

    private static final Column<ConversationSequence, String> COL_CONVERSATION_ID =
            Column.string("conversation_id", ConversationSequence::getConversationId);
    private static final Column<ConversationSequence, Long> COL_MAX_SEQ =
            Column.int64("max_seq", ConversationSequence::getMaxSeq);
    private static final Column<ConversationSequence, Long> COL_MIN_SEQ =
            Column.int64("min_seq", ConversationSequence::getMinSeq);

    private static final TableSpec<ConversationSequence> TABLE = TableSpec.<ConversationSequence>builder("im_conversation_sequence")
            .pk(COL_CONVERSATION_ID)
            .column(COL_MAX_SEQ)
            .column(COL_MIN_SEQ)
            .rowMapper(JdbcConversationSequenceRepository::mapRow)
            .build();

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final String upsertAddMaxSeqSql;
    private final String upsertMaxSeqSql;
    private final String upsertMinSeqSql;

    public JdbcConversationSequenceRepository(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
        Objects.requireNonNull(dialect, "dialect");
        this.upsertAddMaxSeqSql = dialect.upsertAdd(TABLE, COL_MAX_SEQ);
        this.upsertMaxSeqSql = dialect.upsert(TABLE, List.of(COL_MAX_SEQ));
        this.upsertMinSeqSql = dialect.upsert(TABLE, List.of(COL_MIN_SEQ));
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
                int updated = jdbcTemplate.update(
                        "UPDATE im_conversation_sequence SET max_seq = max_seq + ? WHERE conversation_id = ?",
                        size,
                        conversationId);
                if (updated == 0) {
                    jdbcTemplate.update(upsertAddMaxSeqSql, TABLE.setter(sequenceRow(conversationId, size, 0L)));
                }
                Long after = jdbcTemplate.queryForObject(
                        "SELECT max_seq FROM im_conversation_sequence WHERE conversation_id = ?",
                        Long.class,
                        conversationId);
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
        jdbcTemplate.update(upsertMaxSeqSql, TABLE.setter(sequenceRow(conversationId, seq, 0L)));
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
            String sql = "SELECT conversation_id, max_seq FROM im_conversation_sequence WHERE conversation_id IN ("
                    + JdbcSqlSupport.placeholders(chunk.size()) + ") AND max_seq > 0";
            jdbcTemplate.query(sql, rs -> {
                result.put(rs.getString("conversation_id"), rs.getLong("max_seq"));
            }, chunk.toArray());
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
        jdbcTemplate.update(upsertMinSeqSql, TABLE.setter(sequenceRow(conversationId, 0L, seq)));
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
        List<ConversationSequence> rows = jdbcTemplate.query(
                TABLE.selectByPkSql(),
                TABLE.rowMapper(),
                conversationId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static ConversationSequence sequenceRow(String conversationId, long maxSeq, long minSeq) {
        ConversationSequence sequence = new ConversationSequence();
        sequence.setConversationId(conversationId);
        sequence.setMaxSeq(maxSeq);
        sequence.setMinSeq(minSeq);
        return sequence;
    }

    private static ConversationSequence mapRow(ResultSet rs, int rowNum) throws SQLException {
        return sequenceRow(COL_CONVERSATION_ID.read(rs), COL_MAX_SEQ.read(rs), COL_MIN_SEQ.read(rs));
    }
}
