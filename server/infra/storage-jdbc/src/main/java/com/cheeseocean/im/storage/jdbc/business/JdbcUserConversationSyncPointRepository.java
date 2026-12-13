package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import com.cheeseocean.im.storage.jdbc.table.Column;
import com.cheeseocean.im.storage.jdbc.table.TableSpec;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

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
 * <p>{@code maxSeq}/{@code readSeq} 批量更新先按主键排序合并最大水位，再基于方言单语句 {@code GREATEST}
 * 原子 upsert 分块批写，保证单调不回退且无 InnoDB 间隙锁死锁。</p>
 *
 * @author xxxcrel
 */
public class JdbcUserConversationSyncPointRepository implements UserConversationSyncPointRepository {

    private static final Column<UserConversationSyncPoint, String> COL_USER_ID =
            Column.string("user_id", UserConversationSyncPoint::getUserId);
    private static final Column<UserConversationSyncPoint, String> COL_CONVERSATION_ID =
            Column.string("conversation_id", UserConversationSyncPoint::getConversationId);
    private static final Column<UserConversationSyncPoint, Long> COL_READ_SEQ =
            Column.int64("read_seq", UserConversationSyncPoint::getReadSeq);
    private static final Column<UserConversationSyncPoint, Long> COL_MAX_SEQ =
            Column.int64("max_seq", UserConversationSyncPoint::getMaxSeq);
    private static final Column<UserConversationSyncPoint, Long> COL_MIN_SEQ =
            Column.int64("min_seq", UserConversationSyncPoint::getMinSeq);

    private static final TableSpec<UserConversationSyncPoint> TABLE =
            TableSpec.<UserConversationSyncPoint>builder("im_user_conversation_sync_point")
                    .pk(COL_USER_ID)
                    .pk(COL_CONVERSATION_ID)
                    .column(COL_READ_SEQ)
                    .column(COL_MAX_SEQ)
                    .column(COL_MIN_SEQ)
                    .rowMapper(JdbcUserConversationSyncPointRepository::mapRow)
                    .build();

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final String upsertReadSeqSql;
    private final String upsertMaxSeqSql;
    private final String upsertMinSeqSql;

    public JdbcUserConversationSyncPointRepository(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
        Objects.requireNonNull(dialect, "dialect");
        this.upsertReadSeqSql = dialect.upsertMonotonicMax(TABLE, COL_READ_SEQ);
        this.upsertMaxSeqSql = dialect.upsertMonotonicMax(TABLE, COL_MAX_SEQ);
        this.upsertMinSeqSql = dialect.upsert(TABLE, List.of(COL_MIN_SEQ));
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
            if (update.readSeq() < 0L) {
                throw new IllegalArgumentException("readSeq must not be negative: " + update.readSeq());
            }
            compacted.merge(new SyncKey(update.userId(), update.conversationId()), update.readSeq(), Math::max);
        }
        if (compacted.isEmpty()) {
            return;
        }
        List<UserConversationSyncPoint> sorted = sortedRows(compacted, true);
        executeChunkedMonotonicUpsert(upsertReadSeqSql, sorted);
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
            if (update.maxSeq() < 0L) {
                throw new IllegalArgumentException("maxSeq must not be negative: " + update.maxSeq());
            }
            compacted.merge(new SyncKey(update.userId(), update.conversationId()), update.maxSeq(), Math::max);
        }
        if (compacted.isEmpty()) {
            return;
        }
        List<UserConversationSyncPoint> sorted = sortedRows(compacted, false);
        executeChunkedMonotonicUpsert(upsertMaxSeqSql, sorted);
    }

    private void executeChunkedMonotonicUpsert(String sql, List<UserConversationSyncPoint> sorted) {
        for (List<UserConversationSyncPoint> chunk : JdbcSqlSupport.chunked(sorted, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
            JdbcSqlSupport.executeWithUpsertRetry(() ->
                    transactionTemplate.executeWithoutResult(status ->
                            jdbcTemplate.batchUpdate(sql, TABLE.batchSetter(chunk))));
        }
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
        if (minSeq < 0L) {
            throw new IllegalArgumentException("minSeq must not be negative: " + minSeq);
        }
        jdbcTemplate.update(upsertMinSeqSql, TABLE.setter(syncPointRow(userId, conversationId, 0L, 0L, minSeq)));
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
                TABLE.selectByPkSql(),
                TABLE.rowMapper(),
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
            String sql = TABLE.selectFromSql() + "WHERE user_id = ? AND conversation_id IN ("
                    + JdbcSqlSupport.placeholders(chunk.size()) + ")";
            List<Object> params = new ArrayList<>(chunk.size() + 1);
            params.add(userId);
            params.addAll(chunk);
            for (UserConversationSyncPoint point : jdbcTemplate.query(sql, TABLE.rowMapper(), params.toArray())) {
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
        return new ArrayList<>(jdbcTemplate.query(TABLE.selectFromSql() + "WHERE user_id = ?", TABLE.rowMapper(), userId));
    }

    private static UserConversationSyncPoint syncPointRow(
            String userId,
            String conversationId,
            long readSeq,
            long maxSeq,
            long minSeq) {
        UserConversationSyncPoint point = new UserConversationSyncPoint();
        point.setId(userId + ":" + conversationId);
        point.setUserId(userId);
        point.setConversationId(conversationId);
        point.setReadSeq(readSeq);
        point.setMaxSeq(maxSeq);
        point.setMinSeq(minSeq);
        return point;
    }

    private static UserConversationSyncPoint mapRow(ResultSet rs, int rowNum) throws SQLException {
        return syncPointRow(
                COL_USER_ID.read(rs),
                COL_CONVERSATION_ID.read(rs),
                COL_READ_SEQ.read(rs),
                COL_MAX_SEQ.read(rs),
                COL_MIN_SEQ.read(rs));
    }

    private static List<UserConversationSyncPoint> sortedRows(Map<SyncKey, Long> compacted, boolean isReadSeq) {
        List<UserConversationSyncPoint> list = new ArrayList<>(compacted.size());
        for (Map.Entry<SyncKey, Long> entry : compacted.entrySet()) {
            long seq = entry.getValue();
            list.add(syncPointRow(
                    entry.getKey().userId(),
                    entry.getKey().conversationId(),
                    isReadSeq ? seq : 0L,
                    isReadSeq ? 0L : seq,
                    0L));
        }
        list.sort(Comparator.comparing(UserConversationSyncPoint::getUserId)
                .thenComparing(UserConversationSyncPoint::getConversationId));
        return list;
    }

    private record SyncKey(String userId, String conversationId) {
    }
}
