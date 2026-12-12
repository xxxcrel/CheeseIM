package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.ConversationSequence;
import com.cheeseocean.im.common.core.business.repository.ConversationSequenceRepository;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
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
 * <p>{@link #allocate(String, long)} 在单行 {@code FOR UPDATE} 事务内保证会话段分配原子无重复、无回退，
 * 并返回分配前的起始 {@code maxSeq}。</p>
 *
 * @author xxxcrel
 */
public class JdbcConversationSequenceRepository implements ConversationSequenceRepository {

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final SqlDialect dialect;
    private final RowMapper<ConversationSequence> rowMapper;

    public JdbcConversationSequenceRepository(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        this.rowMapper = this::mapRow;
    }

    @Override
    public long allocate(String conversationId, long size) {
        if (JdbcSqlSupport.isBlank(conversationId)) {
            throw new IllegalArgumentException("conversationId required");
        }
        Long start = transactionTemplate.execute(status -> {
            jdbcTemplate.update(dialect.insertConversationSequenceIgnoreSql(), conversationId, 0L, 0L);
            Long current = jdbcTemplate.queryForObject(
                    "SELECT max_seq FROM im_conversation_sequence WHERE conversation_id = ? FOR UPDATE",
                    Long.class,
                    conversationId);
            long before = current == null ? 0L : current;
            jdbcTemplate.update(
                    "UPDATE im_conversation_sequence SET max_seq = max_seq + ? WHERE conversation_id = ?",
                    size,
                    conversationId);
            return before;
        });
        return start == null ? 0L : start;
    }

    @Override
    public void setMaxSeq(String conversationId, long seq) {
        if (JdbcSqlSupport.isBlank(conversationId)) {
            return;
        }
        int inserted = jdbcTemplate.update(dialect.insertConversationSequenceIgnoreSql(), conversationId, seq, 0L);
        if (inserted == 0) {
            jdbcTemplate.update(
                    "UPDATE im_conversation_sequence SET max_seq = ? WHERE conversation_id = ?",
                    seq,
                    conversationId);
        }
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
                    + JdbcSqlSupport.placeholders(chunk.size()) + ")";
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
        int inserted = jdbcTemplate.update(dialect.insertConversationSequenceIgnoreSql(), conversationId, 0L, seq);
        if (inserted == 0) {
            jdbcTemplate.update(
                    "UPDATE im_conversation_sequence SET min_seq = ? WHERE conversation_id = ?",
                    seq,
                    conversationId);
        }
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
                "SELECT conversation_id, max_seq, min_seq FROM im_conversation_sequence WHERE conversation_id = ?",
                rowMapper,
                conversationId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private ConversationSequence mapRow(ResultSet rs, int rowNum) throws SQLException {
        ConversationSequence sequence = new ConversationSequence();
        sequence.setConversationId(rs.getString("conversation_id"));
        sequence.setMaxSeq(rs.getLong("max_seq"));
        sequence.setMinSeq(rs.getLong("min_seq"));
        return sequence;
    }
}
