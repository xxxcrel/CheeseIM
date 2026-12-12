package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.Friendship;
import com.cheeseocean.im.common.core.business.repository.FriendshipRepository;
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
 * {@link FriendshipRepository} 的关系型共享 JDBC 实现。
 *
 * @author xxxcrel
 */
public class JdbcFriendshipRepository implements FriendshipRepository {

    private static final String SELECT_COLUMNS = """
            SELECT owner_user_id, friend_user_id, remark, add_source, operator_user_id, is_pinned, ex, created_at
            FROM im_friendship
            """;

    private static final Map<String, String> ALLOWED_COLUMNS = Map.of(
            "remark", "remark",
            "addSource", "add_source",
            "operatorUserId", "operator_user_id",
            "operatorId", "operator_user_id",
            "isPinned", "is_pinned",
            "pinned", "is_pinned",
            "ex", "ex",
            "createdAt", "created_at"
    );

    private final JdbcTemplate jdbcTemplate;
    private final SqlDialect dialect;
    private final RowMapper<Friendship> rowMapper;

    public JdbcFriendshipRepository(JdbcTemplate jdbcTemplate, SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        this.rowMapper = this::mapRow;
    }

    @Override
    public void saveAll(List<Friendship> friendships) {
        if (friendships == null || friendships.isEmpty()) {
            return;
        }
        List<Friendship> valid = friendships.stream()
                .filter(f -> f != null
                        && !JdbcSqlSupport.isBlank(f.getUserId())
                        && !JdbcSqlSupport.isBlank(f.getFriendId()))
                .toList();
        if (valid.isEmpty()) {
            return;
        }
        int[] counts = jdbcTemplate.batchUpdate(dialect.insertFriendshipIgnoreSql(), new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                Friendship f = valid.get(i);
                ps.setString(1, f.getUserId());
                ps.setString(2, f.getFriendId());
                ps.setString(3, f.getRemark());
                ps.setInt(4, f.getAddSource());
                ps.setString(5, f.getOperatorId());
                ps.setBoolean(6, f.isPinned());
                ps.setString(7, f.getEx());
                ps.setLong(8, f.getCreatedAt());
            }

            @Override
            public int getBatchSize() {
                return valid.size();
            }
        });
        List<Friendship> toUpdate = JdbcSqlSupport.filterNotInserted(valid, counts);
        if (!toUpdate.isEmpty()) {
            jdbcTemplate.batchUpdate(
                    """
                    UPDATE im_friendship
                    SET remark = ?, add_source = ?, operator_user_id = ?, is_pinned = ?, ex = ?
                    WHERE owner_user_id = ? AND friend_user_id = ?
                    """,
                    new BatchPreparedStatementSetter() {
                        @Override
                        public void setValues(PreparedStatement ps, int i) throws SQLException {
                            Friendship f = toUpdate.get(i);
                            ps.setString(1, f.getRemark());
                            ps.setInt(2, f.getAddSource());
                            ps.setString(3, f.getOperatorId());
                            ps.setBoolean(4, f.isPinned());
                            ps.setString(5, f.getEx());
                            ps.setString(6, f.getUserId());
                            ps.setString(7, f.getFriendId());
                        }

                        @Override
                        public int getBatchSize() {
                            return toUpdate.size();
                        }
                    });
        }
    }

    @Override
    public void delete(String ownerUserId, List<String> friendUserIds) {
        List<String> validFriends = JdbcSqlSupport.distinctNonBlank(friendUserIds);
        if (JdbcSqlSupport.isBlank(ownerUserId) || validFriends.isEmpty()) {
            return;
        }
        for (List<String> chunk : JdbcSqlSupport.chunked(validFriends)) {
            String sql = "DELETE FROM im_friendship WHERE owner_user_id = ? AND friend_user_id IN ("
                    + JdbcSqlSupport.placeholders(chunk.size()) + ")";
            List<Object> params = new ArrayList<>(chunk.size() + 1);
            params.add(ownerUserId);
            params.addAll(chunk);
            jdbcTemplate.update(sql, params.toArray());
        }
    }

    @Override
    public void updateFields(String ownerUserId, String friendUserId, Map<String, Object> fields) {
        if (JdbcSqlSupport.isBlank(ownerUserId) || JdbcSqlSupport.isBlank(friendUserId)
                || fields == null || fields.isEmpty()) {
            return;
        }
        JdbcSqlSupport.DynamicSetClause setClause = JdbcSqlSupport.buildDynamicSet(fields, ALLOWED_COLUMNS);
        if (setClause.sql().isEmpty()) {
            return;
        }
        List<Object> params = new ArrayList<>(setClause.params());
        params.add(ownerUserId);
        params.add(friendUserId);
        jdbcTemplate.update(
                "UPDATE im_friendship SET " + setClause.sql() + " WHERE owner_user_id = ? AND friend_user_id = ?",
                params.toArray());
    }

    @Override
    public void updateBatchFields(String ownerUserId, List<String> friendUserIds, Map<String, Object> fields) {
        List<String> validFriends = JdbcSqlSupport.distinctNonBlank(friendUserIds);
        if (JdbcSqlSupport.isBlank(ownerUserId) || validFriends.isEmpty() || fields == null || fields.isEmpty()) {
            return;
        }
        JdbcSqlSupport.DynamicSetClause setClause = JdbcSqlSupport.buildDynamicSet(fields, ALLOWED_COLUMNS);
        if (setClause.sql().isEmpty()) {
            return;
        }
        for (List<String> chunk : JdbcSqlSupport.chunked(validFriends)) {
            String sql = "UPDATE im_friendship SET " + setClause.sql()
                    + " WHERE owner_user_id = ? AND friend_user_id IN ("
                    + JdbcSqlSupport.placeholders(chunk.size()) + ")";
            List<Object> params = new ArrayList<>(setClause.params().size() + chunk.size() + 1);
            params.addAll(setClause.params());
            params.add(ownerUserId);
            params.addAll(chunk);
            jdbcTemplate.update(sql, params.toArray());
        }
    }

    @Override
    public Friendship find(String ownerUserId, String friendUserId) {
        if (JdbcSqlSupport.isBlank(ownerUserId) || JdbcSqlSupport.isBlank(friendUserId)) {
            return null;
        }
        List<Friendship> rows = jdbcTemplate.query(
                SELECT_COLUMNS + "WHERE owner_user_id = ? AND friend_user_id = ?",
                rowMapper,
                ownerUserId,
                friendUserId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Override
    public List<Friendship> findFriends(String ownerUserId, List<String> friendUserIds) {
        List<String> validFriends = JdbcSqlSupport.distinctNonBlank(friendUserIds);
        if (JdbcSqlSupport.isBlank(ownerUserId) || validFriends.isEmpty()) {
            return new ArrayList<>();
        }
        List<Friendship> results = new ArrayList<>(validFriends.size());
        for (List<String> chunk : JdbcSqlSupport.chunked(validFriends)) {
            String sql = SELECT_COLUMNS + "WHERE owner_user_id = ? AND friend_user_id IN ("
                    + JdbcSqlSupport.placeholders(chunk.size()) + ")";
            List<Object> params = new ArrayList<>(chunk.size() + 1);
            params.add(ownerUserId);
            params.addAll(chunk);
            results.addAll(jdbcTemplate.query(sql, rowMapper, params.toArray()));
        }
        return results;
    }

    @Override
    public List<Friendship> findReverseFriends(String friendUserId, List<String> ownerUserIds) {
        List<String> validOwners = JdbcSqlSupport.distinctNonBlank(ownerUserIds);
        if (JdbcSqlSupport.isBlank(friendUserId) || validOwners.isEmpty()) {
            return new ArrayList<>();
        }
        List<Friendship> results = new ArrayList<>(validOwners.size());
        for (List<String> chunk : JdbcSqlSupport.chunked(validOwners)) {
            String sql = SELECT_COLUMNS + "WHERE friend_user_id = ? AND owner_user_id IN ("
                    + JdbcSqlSupport.placeholders(chunk.size()) + ")";
            List<Object> params = new ArrayList<>(chunk.size() + 1);
            params.add(friendUserId);
            params.addAll(chunk);
            results.addAll(jdbcTemplate.query(sql, rowMapper, params.toArray()));
        }
        return results;
    }

    @Override
    public List<Friendship> findOwnerFriends(String ownerUserId, int limit, int offset) {
        if (JdbcSqlSupport.isBlank(ownerUserId)) {
            return List.of();
        }
        int safeOffset = Math.max(0, offset);
        if (limit > 0) {
            String sql = SELECT_COLUMNS
                    + "WHERE owner_user_id = ? ORDER BY is_pinned DESC, created_at DESC LIMIT ? OFFSET ?";
            return jdbcTemplate.query(sql, rowMapper, ownerUserId, limit, safeOffset);
        }
        String sql = SELECT_COLUMNS
                + "WHERE owner_user_id = ? ORDER BY is_pinned DESC, created_at DESC LIMIT ? OFFSET ?";
        return jdbcTemplate.query(sql, rowMapper, ownerUserId, Integer.MAX_VALUE, safeOffset);
    }

    @Override
    public List<String> findOwnerFriendUserIds(String ownerUserId, int limit) {
        if (JdbcSqlSupport.isBlank(ownerUserId)) {
            return List.of();
        }
        if (limit > 0) {
            return jdbcTemplate.query(
                    "SELECT friend_user_id FROM im_friendship WHERE owner_user_id = ? ORDER BY is_pinned DESC, created_at DESC LIMIT ?",
                    (rs, rowNum) -> rs.getString(1),
                    ownerUserId,
                    limit);
        }
        return jdbcTemplate.query(
                "SELECT friend_user_id FROM im_friendship WHERE owner_user_id = ? ORDER BY is_pinned DESC, created_at DESC",
                (rs, rowNum) -> rs.getString(1),
                ownerUserId);
    }

    @Override
    public List<String> findOwnersByFriendUserId(String friendUserId) {
        if (JdbcSqlSupport.isBlank(friendUserId)) {
            return List.of();
        }
        return jdbcTemplate.query(
                "SELECT owner_user_id FROM im_friendship WHERE friend_user_id = ?",
                (rs, rowNum) -> rs.getString(1),
                friendUserId);
    }

    private Friendship mapRow(ResultSet rs, int rowNum) throws SQLException {
        String ownerUserId = rs.getString("owner_user_id");
        String friendUserId = rs.getString("friend_user_id");
        Friendship friendship = new Friendship();
        friendship.setId(ownerUserId + ":" + friendUserId);
        friendship.setUserId(ownerUserId);
        friendship.setFriendId(friendUserId);
        friendship.setRemark(rs.getString("remark"));
        friendship.setAddSource(rs.getInt("add_source"));
        friendship.setOperatorId(rs.getString("operator_user_id"));
        friendship.setPinned(rs.getBoolean("is_pinned"));
        friendship.setEx(rs.getString("ex"));
        friendship.setCreatedAt(rs.getLong("created_at"));
        return friendship;
    }
}
