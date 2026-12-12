package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.FriendRequest;
import com.cheeseocean.im.common.api.enums.HandleResultEnum;
import com.cheeseocean.im.common.core.business.repository.FriendRequestRepository;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * {@link FriendRequestRepository} 的关系型共享 JDBC 实现。
 *
 * @author xxxcrel
 */
public class JdbcFriendRequestRepository implements FriendRequestRepository {

    private static final String SELECT_COLUMNS = """
            SELECT from_user_id, to_user_id, handle_result, req_msg, handler_user_id,
                   handle_msg, handle_time, ex, create_time, updated_at
            FROM im_friend_request
            """;

    private static final Map<String, String> ALLOWED_COLUMNS = Map.of(
            "handleResult", "handle_result",
            "reqMsg", "req_msg",
            "handlerUserId", "handler_user_id",
            "handleMsg", "handle_msg",
            "handleTime", "handle_time",
            "ex", "ex",
            "createTime", "create_time",
            "updatedAt", "updated_at"
    );

    private final JdbcTemplate jdbcTemplate;
    private final SqlDialect dialect;
    private final RowMapper<FriendRequest> rowMapper;

    public JdbcFriendRequestRepository(JdbcTemplate jdbcTemplate, SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        this.rowMapper = this::mapRow;
    }

    @Override
    public void saveAll(List<FriendRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            return;
        }
        List<FriendRequest> valid = requests.stream()
                .filter(r -> r != null
                        && !JdbcSqlSupport.isBlank(r.getFromUserId())
                        && !JdbcSqlSupport.isBlank(r.getToUserId()))
                .toList();
        if (valid.isEmpty()) {
            return;
        }
        int[] counts = jdbcTemplate.batchUpdate(dialect.insertFriendRequestIgnoreSql(), new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                FriendRequest r = valid.get(i);
                ps.setString(1, r.getFromUserId());
                ps.setString(2, r.getToUserId());
                ps.setInt(3, r.getHandleResult() != null ? r.getHandleResult().getCode() : 0);
                ps.setString(4, r.getReqMsg());
                ps.setString(5, r.getHandlerUserId());
                ps.setString(6, r.getHandleMsg());
                ps.setLong(7, r.getHandleTime());
                ps.setString(8, r.getEx());
                ps.setLong(9, r.getCreateTime());
                ps.setLong(10, r.getUpdatedAt());
            }

            @Override
            public int getBatchSize() {
                return valid.size();
            }
        });
        List<FriendRequest> toUpdate = JdbcSqlSupport.filterNotInserted(valid, counts);
        if (!toUpdate.isEmpty()) {
            jdbcTemplate.batchUpdate(
                    """
                    UPDATE im_friend_request
                    SET handle_result = ?, req_msg = ?, handler_user_id = ?, handle_msg = ?,
                        handle_time = ?, ex = ?, updated_at = ?
                    WHERE from_user_id = ? AND to_user_id = ?
                    """,
                    new BatchPreparedStatementSetter() {
                        @Override
                        public void setValues(PreparedStatement ps, int i) throws SQLException {
                            FriendRequest r = toUpdate.get(i);
                            ps.setInt(1, r.getHandleResult() != null ? r.getHandleResult().getCode() : 0);
                            ps.setString(2, r.getReqMsg());
                            ps.setString(3, r.getHandlerUserId());
                            ps.setString(4, r.getHandleMsg());
                            ps.setLong(5, r.getHandleTime());
                            ps.setString(6, r.getEx());
                            ps.setLong(7, r.getUpdatedAt());
                            ps.setString(8, r.getFromUserId());
                            ps.setString(9, r.getToUserId());
                        }

                        @Override
                        public int getBatchSize() {
                            return toUpdate.size();
                        }
                    });
        }
    }

    @Override
    public void updateFields(String fromUserId, String toUserId, Map<String, Object> fields) {
        if (JdbcSqlSupport.isBlank(fromUserId) || JdbcSqlSupport.isBlank(toUserId)
                || fields == null || fields.isEmpty()) {
            return;
        }
        JdbcSqlSupport.DynamicSetClause setClause = JdbcSqlSupport.buildDynamicSet(fields, ALLOWED_COLUMNS);
        if (setClause.sql().isEmpty()) {
            return;
        }
        List<Object> params = new ArrayList<>(setClause.params());
        params.add(fromUserId);
        params.add(toUserId);
        jdbcTemplate.update(
                "UPDATE im_friend_request SET " + setClause.sql() + " WHERE from_user_id = ? AND to_user_id = ?",
                params.toArray());
    }

    @Override
    public void update(FriendRequest request) {
        if (request == null || JdbcSqlSupport.isBlank(request.getFromUserId())
                || JdbcSqlSupport.isBlank(request.getToUserId())) {
            return;
        }
        saveAll(List.of(request));
    }

    @Override
    public void delete(String fromUserId, String toUserId) {
        if (JdbcSqlSupport.isBlank(fromUserId) || JdbcSqlSupport.isBlank(toUserId)) {
            return;
        }
        jdbcTemplate.update(
                "DELETE FROM im_friend_request WHERE from_user_id = ? AND to_user_id = ?",
                fromUserId,
                toUserId);
    }

    @Override
    public FriendRequest find(String fromUserId, String toUserId) {
        if (JdbcSqlSupport.isBlank(fromUserId) || JdbcSqlSupport.isBlank(toUserId)) {
            return null;
        }
        List<FriendRequest> rows = jdbcTemplate.query(
                SELECT_COLUMNS + "WHERE from_user_id = ? AND to_user_id = ?",
                rowMapper,
                fromUserId,
                toUserId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Override
    public List<FriendRequest> findBothDirections(String userA, String userB) {
        if (JdbcSqlSupport.isBlank(userA) || JdbcSqlSupport.isBlank(userB)) {
            return new ArrayList<>();
        }
        String sql = SELECT_COLUMNS
                + "WHERE (from_user_id = ? AND to_user_id = ?) OR (from_user_id = ? AND to_user_id = ?) "
                + "ORDER BY updated_at DESC";
        return new ArrayList<>(jdbcTemplate.query(sql, rowMapper, userA, userB, userB, userA));
    }

    @Override
    public List<FriendRequest> findIncoming(String toUserId, List<Integer> handleResults, int limit, int offset) {
        return findByDirection("to_user_id", toUserId, handleResults, limit, offset);
    }

    @Override
    public List<FriendRequest> findOutgoing(String fromUserId, List<Integer> handleResults, int limit, int offset) {
        return findByDirection("from_user_id", fromUserId, handleResults, limit, offset);
    }

    @Override
    public long countUnhandled(String toUserId, long afterTs) {
        if (JdbcSqlSupport.isBlank(toUserId)) {
            return 0L;
        }
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM im_friend_request WHERE to_user_id = ? AND handle_result = ? AND updated_at > ?",
                Long.class,
                toUserId,
                HandleResultEnum.PENDING.getCode(),
                afterTs);
        return count == null ? 0L : count;
    }

    private List<FriendRequest> findByDirection(
            String directionColumn,
            String userId,
            List<Integer> handleResults,
            int limit,
            int offset) {
        if (JdbcSqlSupport.isBlank(userId)) {
            return new ArrayList<>();
        }
        StringBuilder sql = new StringBuilder(SELECT_COLUMNS)
                .append("WHERE ").append(directionColumn).append(" = ? ");
        List<Object> params = new ArrayList<>();
        params.add(userId);
        if (handleResults != null && !handleResults.isEmpty()) {
            sql.append("AND handle_result IN (")
                    .append(JdbcSqlSupport.placeholders(handleResults.size()))
                    .append(") ");
            params.addAll(handleResults);
        }
        sql.append("ORDER BY updated_at DESC LIMIT ? OFFSET ?");
        params.add(limit > 0 ? limit : Integer.MAX_VALUE);
        params.add(Math.max(0, offset));
        return new ArrayList<>(jdbcTemplate.query(sql.toString(), rowMapper, params.toArray()));
    }

    private FriendRequest mapRow(ResultSet rs, int rowNum) throws SQLException {
        String fromUserId = rs.getString("from_user_id");
        String toUserId = rs.getString("to_user_id");
        FriendRequest request = new FriendRequest();
        request.setId(fromUserId + ":" + toUserId);
        request.setFromUserId(fromUserId);
        request.setToUserId(toUserId);
        request.setHandleResult(HandleResultEnum.fromCode(rs.getInt("handle_result")));
        request.setReqMsg(rs.getString("req_msg"));
        request.setHandlerUserId(rs.getString("handler_user_id"));
        request.setHandleMsg(rs.getString("handle_msg"));
        request.setHandleTime(rs.getLong("handle_time"));
        request.setEx(rs.getString("ex"));
        request.setCreateTime(rs.getLong("create_time"));
        request.setUpdatedAt(rs.getLong("updated_at"));
        return request;
    }
}
