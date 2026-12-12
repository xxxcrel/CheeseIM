package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * {@link UserConversationSyncPointRepository} 的关系型共享 JDBC 实现。
 *
 * <p>{@code maxSeq}/{@code readSeq} 批量更新先按主键排序合并最大水位，优先执行单 RTT {@code UPDATE CASE WHEN}
 * 命中存量热行，仅对缺失行补做幂等插入并处理首次并发竞争，保证单调不回退且无死锁。</p>
 *
 * @author xxxcrel
 */
public class JdbcUserConversationSyncPointRepository implements UserConversationSyncPointRepository {

    private static final String SELECT_COLUMNS = """
            SELECT user_id, conversation_id, read_seq, max_seq, min_seq
            FROM im_user_conversation_sync_point
            """;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final SqlDialect dialect;
    private final RowMapper<UserConversationSyncPoint> rowMapper;

    public JdbcUserConversationSyncPointRepository(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        this.rowMapper = this::mapRow;
    }

    @Override
    public void updateReadSeq(String userId, String conversationId, long readSeq) {
        updateReadSeqBatch(List.of(new ReadSeqUpdate(userId, conversationId, readSeq)));
    }

    @Override
    public void updateReadSeqBatch(List<ReadSeqUpdate> updates) {
        if (updates == null || updates.isEmpty()) {
            return;
        }
        Map<SyncKey, Long> compacted = new LinkedHashMap<>();
        for (ReadSeqUpdate update : updates) {
            if (update == null || JdbcSqlSupport.isBlank(update.userId())
                    || JdbcSqlSupport.isBlank(update.conversationId())) {
                continue;
            }
            compacted.merge(new SyncKey(update.userId(), update.conversationId()), update.readSeq(), Math::max);
        }
        if (compacted.isEmpty()) {
            return;
        }
        List<SeqEntry> sorted = sortedEntries(compacted);
        transactionTemplate.executeWithoutResult(status -> updateMonotonicColumn("read_seq", sorted, true));
    }

    @Override
    public long getMaxSeq(String userId, String conversationId) {
        return find(userId, conversationId).map(UserConversationSyncPoint::getMaxSeq).orElse(0L);
    }

    @Override
    public void updateMaxSeq(String userId, String conversationId, long maxSeq) {
        updateMaxSeqBatch(List.of(new MaxSeqUpdate(userId, conversationId, maxSeq)));
    }

    @Override
    public void updateMaxSeqBatch(List<MaxSeqUpdate> updates) {
        if (updates == null || updates.isEmpty()) {
            return;
        }
        Map<SyncKey, Long> compacted = new LinkedHashMap<>();
        for (MaxSeqUpdate update : updates) {
            if (update == null || JdbcSqlSupport.isBlank(update.userId())
                    || JdbcSqlSupport.isBlank(update.conversationId())) {
                continue;
            }
            compacted.merge(new SyncKey(update.userId(), update.conversationId()), update.maxSeq(), Math::max);
        }
        if (compacted.isEmpty()) {
            return;
        }
        List<SeqEntry> sorted = sortedEntries(compacted);
        transactionTemplate.executeWithoutResult(status -> updateMonotonicColumn("max_seq", sorted, false));
    }

    private void updateMonotonicColumn(String column, List<SeqEntry> entries, boolean isReadSeq) {
        String updateSql = "UPDATE im_user_conversation_sync_point SET " + column
                + " = CASE WHEN " + column + " < ? THEN ? ELSE " + column
                + " END WHERE user_id = ? AND conversation_id = ?";
        int[] updated = executeMonotonicUpdate(updateSql, entries);
        List<SeqEntry> missing = JdbcSqlSupport.filterNotInserted(entries, updated);
        if (missing.isEmpty()) {
            return;
        }
        int[] inserted = jdbcTemplate.batchUpdate(dialect.insertSyncPointIgnoreSql(), new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                SeqEntry entry = missing.get(i);
                ps.setString(1, entry.userId());
                ps.setString(2, entry.conversationId());
                ps.setLong(3, isReadSeq ? entry.seq() : 0L);
                ps.setLong(4, isReadSeq ? 0L : entry.seq());
                ps.setLong(5, 0L);
            }

            @Override
            public int getBatchSize() {
                return missing.size();
            }
        });
        List<SeqEntry> raced = JdbcSqlSupport.filterNotInserted(missing, inserted);
        if (!raced.isEmpty()) {
            executeMonotonicUpdate(updateSql, raced);
        }
    }

    private int[] executeMonotonicUpdate(String updateSql, List<SeqEntry> entries) {
        return jdbcTemplate.batchUpdate(updateSql, new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                SeqEntry entry = entries.get(i);
                ps.setLong(1, entry.seq());
                ps.setLong(2, entry.seq());
                ps.setString(3, entry.userId());
                ps.setString(4, entry.conversationId());
            }

            @Override
            public int getBatchSize() {
                return entries.size();
            }
        });
    }

    @Override
    public long getMinSeq(String userId, String conversationId) {
        return find(userId, conversationId).map(UserConversationSyncPoint::getMinSeq).orElse(0L);
    }

    @Override
    public void updateMinSeq(String userId, String conversationId, long minSeq) {
        if (JdbcSqlSupport.isBlank(userId) || JdbcSqlSupport.isBlank(conversationId)) {
            return;
        }
        transactionTemplate.executeWithoutResult(status -> {
            int updated = jdbcTemplate.update(
                    "UPDATE im_user_conversation_sync_point SET min_seq = ? WHERE user_id = ? AND conversation_id = ?",
                    minSeq,
                    userId,
                    conversationId);
            if (updated == 0) {
                int inserted = jdbcTemplate.update(
                        dialect.insertSyncPointIgnoreSql(),
                        userId,
                        conversationId,
                        0L,
                        0L,
                        minSeq);
                if (inserted == 0) {
                    jdbcTemplate.update(
                            "UPDATE im_user_conversation_sync_point SET min_seq = ? WHERE user_id = ? AND conversation_id = ?",
                            minSeq,
                            userId,
                            conversationId);
                }
            }
        });
    }

    @Override
    public long getReadSeq(String userId, String conversationId) {
        return find(userId, conversationId).map(UserConversationSyncPoint::getReadSeq).orElse(0L);
    }

    @Override
    public Map<String, Long> getReadSeqMap(String userId, List<String> conversationIds) {
        List<String> validIds = JdbcSqlSupport.distinctNonBlank(conversationIds);
        Map<String, Long> result = new LinkedHashMap<>();
        if (JdbcSqlSupport.isBlank(userId) || validIds.isEmpty()) {
            return result;
        }
        for (String conversationId : validIds) {
            result.put(conversationId, 0L);
        }
        for (List<String> chunk : JdbcSqlSupport.chunked(validIds)) {
            String sql = "SELECT conversation_id, read_seq FROM im_user_conversation_sync_point "
                    + "WHERE user_id = ? AND conversation_id IN (" + JdbcSqlSupport.placeholders(chunk.size()) + ")";
            List<Object> params = new ArrayList<>(chunk.size() + 1);
            params.add(userId);
            params.addAll(chunk);
            jdbcTemplate.query(sql, rs -> {
                result.put(rs.getString("conversation_id"), rs.getLong("read_seq"));
            }, params.toArray());
        }
        return result;
    }

    @Override
    public Optional<UserConversationSyncPoint> find(String userId, String conversationId) {
        if (JdbcSqlSupport.isBlank(userId) || JdbcSqlSupport.isBlank(conversationId)) {
            return Optional.empty();
        }
        List<UserConversationSyncPoint> rows = jdbcTemplate.query(
                SELECT_COLUMNS + "WHERE user_id = ? AND conversation_id = ?",
                rowMapper,
                userId,
                conversationId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public List<UserConversationSyncPoint> findByIds(String userId, List<String> conversationIds) {
        List<String> validIds = JdbcSqlSupport.distinctNonBlank(conversationIds);
        if (JdbcSqlSupport.isBlank(userId) || validIds.isEmpty()) {
            return new ArrayList<>();
        }
        Map<String, UserConversationSyncPoint> byConv = new LinkedHashMap<>(validIds.size());
        for (List<String> chunk : JdbcSqlSupport.chunked(validIds)) {
            String sql = SELECT_COLUMNS + "WHERE user_id = ? AND conversation_id IN ("
                    + JdbcSqlSupport.placeholders(chunk.size()) + ")";
            List<Object> params = new ArrayList<>(chunk.size() + 1);
            params.add(userId);
            params.addAll(chunk);
            for (UserConversationSyncPoint point : jdbcTemplate.query(sql, rowMapper, params.toArray())) {
                byConv.putIfAbsent(point.getConversationId(), point);
            }
        }
        List<UserConversationSyncPoint> ordered = new ArrayList<>(byConv.size());
        for (String conversationId : validIds) {
            UserConversationSyncPoint point = byConv.get(conversationId);
            if (point != null) {
                ordered.add(point);
            }
        }
        return ordered;
    }

    @Override
    public List<UserConversationSyncPoint> findByUserId(String userId) {
        if (JdbcSqlSupport.isBlank(userId)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(jdbcTemplate.query(SELECT_COLUMNS + "WHERE user_id = ?", rowMapper, userId));
    }

    private UserConversationSyncPoint mapRow(ResultSet rs, int rowNum) throws SQLException {
        String userId = rs.getString("user_id");
        String conversationId = rs.getString("conversation_id");
        UserConversationSyncPoint point = new UserConversationSyncPoint();
        point.setId(userId + ":" + conversationId);
        point.setUserId(userId);
        point.setConversationId(conversationId);
        point.setReadSeq(rs.getLong("read_seq"));
        point.setMaxSeq(rs.getLong("max_seq"));
        point.setMinSeq(rs.getLong("min_seq"));
        return point;
    }

    private static List<SeqEntry> sortedEntries(Map<SyncKey, Long> compacted) {
        List<SeqEntry> list = new ArrayList<>(compacted.size());
        for (Map.Entry<SyncKey, Long> entry : compacted.entrySet()) {
            list.add(new SeqEntry(entry.getKey().userId(), entry.getKey().conversationId(), entry.getValue()));
        }
        list.sort(Comparator.comparing(SeqEntry::userId).thenComparing(SeqEntry::conversationId));
        return list;
    }

    private record SyncKey(String userId, String conversationId) {
    }

    private record SeqEntry(String userId, String conversationId, long seq) {
    }
}
