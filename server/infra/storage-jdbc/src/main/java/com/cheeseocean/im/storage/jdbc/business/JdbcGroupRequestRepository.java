package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.GroupRequest;
import com.cheeseocean.im.common.api.enums.HandleResultEnum;
import com.cheeseocean.im.common.core.business.repository.GroupRequestRepository;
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
import java.util.Optional;

/**
 * {@link GroupRequestRepository} 的关系型共享 JDBC 实现。
 *
 * @author xxxcrel
 */
public class JdbcGroupRequestRepository implements GroupRequestRepository {

    private static final String SELECT_COLUMNS = """
            SELECT user_id, group_id, handle_result, req_msg, handled_msg, handle_user_id,
                   handled_time, join_source, inviter_user_id, ex, req_time
            FROM im_group_request
            """;

    private static final Map<String, String> ALLOWED_COLUMNS = Map.of(
            "handleResult", "handle_result",
            "reqMsg", "req_msg",
            "handledMsg", "handled_msg",
            "handleUserId", "handle_user_id",
            "handledTime", "handled_time",
            "joinSource", "join_source",
            "inviterUserId", "inviter_user_id",
            "ex", "ex",
            "reqTime", "req_time"
    );

    private final JdbcTemplate jdbcTemplate;
    private final SqlDialect dialect;
    private final RowMapper<GroupRequest> rowMapper;

    public JdbcGroupRequestRepository(JdbcTemplate jdbcTemplate, SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        this.rowMapper = this::mapRow;
    }

    @Override
    public Optional<GroupRequest> findByUserAndGroup(String userId, String groupId) {
        if (JdbcSqlSupport.isBlank(userId) || JdbcSqlSupport.isBlank(groupId)) {
            return Optional.empty();
        }
        List<GroupRequest> rows = jdbcTemplate.query(
                SELECT_COLUMNS + "WHERE user_id = ? AND group_id = ?",
                rowMapper,
                userId,
                groupId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public List<GroupRequest> findByGroup(String groupId, List<String> userIds) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return List.of();
        }
        List<String> validUsers = JdbcSqlSupport.distinctNonBlank(userIds);
        if (validUsers.isEmpty()) {
            return jdbcTemplate.query(SELECT_COLUMNS + "WHERE group_id = ?", rowMapper, groupId);
        }
        List<GroupRequest> results = new ArrayList<>(validUsers.size());
        for (List<String> chunk : JdbcSqlSupport.chunked(validUsers)) {
            String sql = SELECT_COLUMNS + "WHERE group_id = ? AND user_id IN ("
                    + JdbcSqlSupport.placeholders(chunk.size()) + ")";
            List<Object> params = new ArrayList<>(chunk.size() + 1);
            params.add(groupId);
            params.addAll(chunk);
            results.addAll(jdbcTemplate.query(sql, rowMapper, params.toArray()));
        }
        return results;
    }

    @Override
    public void saveAll(List<GroupRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            return;
        }
        List<GroupRequest> valid = requests.stream()
                .filter(r -> r != null
                        && !JdbcSqlSupport.isBlank(r.getUserId())
                        && !JdbcSqlSupport.isBlank(r.getGroupId()))
                .toList();
        if (valid.isEmpty()) {
            return;
        }
        int[] counts = jdbcTemplate.batchUpdate(dialect.insertGroupRequestIgnoreSql(), new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                GroupRequest r = valid.get(i);
                ps.setString(1, r.getUserId());
                ps.setString(2, r.getGroupId());
                ps.setInt(3, r.getHandleResult() != null
                        ? r.getHandleResult().getCode() : HandleResultEnum.PENDING.getCode());
                ps.setString(4, r.getReqMsg());
                ps.setString(5, r.getHandledMsg());
                ps.setString(6, r.getHandleUserId());
                ps.setLong(7, r.getHandledTime());
                ps.setInt(8, r.getJoinSource());
                ps.setString(9, r.getInviterUserId());
                ps.setString(10, r.getEx());
                ps.setLong(11, r.getReqTime());
            }

            @Override
            public int getBatchSize() {
                return valid.size();
            }
        });
        List<GroupRequest> toUpdate = JdbcSqlSupport.filterNotInserted(valid, counts);
        if (!toUpdate.isEmpty()) {
            jdbcTemplate.batchUpdate(
                    """
                    UPDATE im_group_request
                    SET handle_result = ?, req_msg = ?, handled_msg = ?, handle_user_id = ?,
                        handled_time = ?, join_source = ?, inviter_user_id = ?, ex = ?
                    WHERE user_id = ? AND group_id = ?
                    """,
                    new BatchPreparedStatementSetter() {
                        @Override
                        public void setValues(PreparedStatement ps, int i) throws SQLException {
                            GroupRequest r = toUpdate.get(i);
                            ps.setInt(1, r.getHandleResult() != null
                                    ? r.getHandleResult().getCode() : HandleResultEnum.PENDING.getCode());
                            ps.setString(2, r.getReqMsg());
                            ps.setString(3, r.getHandledMsg());
                            ps.setString(4, r.getHandleUserId());
                            ps.setLong(5, r.getHandledTime());
                            ps.setInt(6, r.getJoinSource());
                            ps.setString(7, r.getInviterUserId());
                            ps.setString(8, r.getEx());
                            ps.setString(9, r.getUserId());
                            ps.setString(10, r.getGroupId());
                        }

                        @Override
                        public int getBatchSize() {
                            return toUpdate.size();
                        }
                    });
        }
    }

    @Override
    public void delete(String userId, String groupId) {
        if (JdbcSqlSupport.isBlank(userId) || JdbcSqlSupport.isBlank(groupId)) {
            return;
        }
        jdbcTemplate.update(
                "DELETE FROM im_group_request WHERE user_id = ? AND group_id = ?",
                userId,
                groupId);
    }

    @Override
    public void updateFields(String userId, String groupId, Map<String, Object> fields) {
        if (JdbcSqlSupport.isBlank(userId) || JdbcSqlSupport.isBlank(groupId)
                || fields == null || fields.isEmpty()) {
            return;
        }
        JdbcSqlSupport.DynamicSetClause setClause = JdbcSqlSupport.buildDynamicSet(fields, ALLOWED_COLUMNS);
        if (setClause.sql().isEmpty()) {
            return;
        }
        List<Object> params = new ArrayList<>(setClause.params());
        params.add(userId);
        params.add(groupId);
        jdbcTemplate.update(
                "UPDATE im_group_request SET " + setClause.sql() + " WHERE user_id = ? AND group_id = ?",
                params.toArray());
    }

    @Override
    public List<GroupRequest> pageByUser(
            String userId,
            List<String> groupIds,
            List<Integer> handleResults,
            int limit,
            int offset) {
        if (JdbcSqlSupport.isBlank(userId)) {
            return new ArrayList<>();
        }
        StringBuilder sql = new StringBuilder(SELECT_COLUMNS).append("WHERE user_id = ? ");
        List<Object> params = new ArrayList<>();
        params.add(userId);
        List<String> validGroups = JdbcSqlSupport.distinctNonBlank(groupIds);
        if (!validGroups.isEmpty()) {
            sql.append("AND group_id IN (").append(JdbcSqlSupport.placeholders(validGroups.size())).append(") ");
            params.addAll(validGroups);
        }
        if (handleResults != null && !handleResults.isEmpty()) {
            sql.append("AND handle_result IN (")
                    .append(JdbcSqlSupport.placeholders(handleResults.size()))
                    .append(") ");
            params.addAll(handleResults);
        }
        sql.append("ORDER BY req_time DESC LIMIT ? OFFSET ?");
        params.add(pageSize(limit));
        params.add(Math.max(0, offset));
        return jdbcTemplate.query(sql.toString(), rowMapper, params.toArray());
    }

    @Override
    public List<GroupRequest> pageByGroups(
            List<String> groupIds,
            List<Integer> handleResults,
            int limit,
            int offset) {
        List<String> validGroups = JdbcSqlSupport.distinctNonBlank(groupIds);
        if (validGroups.isEmpty()) {
            return new ArrayList<>();
        }
        StringBuilder sql = new StringBuilder(SELECT_COLUMNS)
                .append("WHERE group_id IN (")
                .append(JdbcSqlSupport.placeholders(validGroups.size()))
                .append(") ");
        List<Object> params = new ArrayList<>(validGroups);
        if (handleResults != null && !handleResults.isEmpty()) {
            sql.append("AND handle_result IN (")
                    .append(JdbcSqlSupport.placeholders(handleResults.size()))
                    .append(") ");
            params.addAll(handleResults);
        }
        sql.append("ORDER BY req_time DESC LIMIT ? OFFSET ?");
        params.add(pageSize(limit));
        params.add(Math.max(0, offset));
        return jdbcTemplate.query(sql.toString(), rowMapper, params.toArray());
    }

    @Override
    public long countUnhandled(List<String> groupIds, long afterTs) {
        List<String> validGroups = JdbcSqlSupport.distinctNonBlank(groupIds);
        if (validGroups.isEmpty()) {
            return 0L;
        }
        long total = 0L;
        for (List<String> chunk : JdbcSqlSupport.chunked(validGroups)) {
            StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM im_group_request WHERE group_id IN (")
                    .append(JdbcSqlSupport.placeholders(chunk.size()))
                    .append(") AND handle_result = ?");
            List<Object> params = new ArrayList<>(chunk.size() + 2);
            params.addAll(chunk);
            params.add(HandleResultEnum.PENDING.getCode());
            if (afterTs > 0L) {
                sql.append(" AND req_time > ?");
                params.add(afterTs);
            }
            Long count = jdbcTemplate.queryForObject(sql.toString(), Long.class, params.toArray());
            if (count != null) {
                total += count;
            }
        }
        return total;
    }

    private GroupRequest mapRow(ResultSet rs, int rowNum) throws SQLException {
        String userId = rs.getString("user_id");
        String groupId = rs.getString("group_id");
        GroupRequest request = new GroupRequest();
        request.setId(userId + ":" + groupId);
        request.setUserId(userId);
        request.setGroupId(groupId);
        request.setHandleResult(HandleResultEnum.fromCode(rs.getInt("handle_result")));
        request.setReqMsg(rs.getString("req_msg"));
        request.setHandledMsg(rs.getString("handled_msg"));
        request.setHandleUserId(rs.getString("handle_user_id"));
        request.setHandledTime(rs.getLong("handled_time"));
        request.setJoinSource(rs.getInt("join_source"));
        request.setInviterUserId(rs.getString("inviter_user_id"));
        request.setEx(rs.getString("ex"));
        request.setReqTime(rs.getLong("req_time"));
        return request;
    }

    private static int pageSize(int limit) {
        return Math.max(1, limit <= 0 ? 50 : limit);
    }
}
