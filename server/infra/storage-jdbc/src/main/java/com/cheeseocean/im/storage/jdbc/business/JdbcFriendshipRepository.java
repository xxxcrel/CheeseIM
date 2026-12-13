package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.Friendship;
import com.cheeseocean.im.common.core.business.repository.FriendshipRepository;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import com.cheeseocean.im.storage.jdbc.table.Column;
import com.cheeseocean.im.storage.jdbc.table.TableSpec;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * {@link FriendshipRepository} 的关系型共享 JDBC 实现。
 *
 * @author xxxcrel
 */
public class JdbcFriendshipRepository implements FriendshipRepository {

    private static final Column<Friendship, String> COL_OWNER_USER_ID =
            Column.string("owner_user_id", Friendship::getUserId);
    private static final Column<Friendship, String> COL_FRIEND_USER_ID =
            Column.string("friend_user_id", Friendship::getFriendId);
    private static final Column<Friendship, String> COL_REMARK = Column.string("remark", Friendship::getRemark);
    private static final Column<Friendship, Integer> COL_ADD_SOURCE =
            Column.int32("add_source", Friendship::getAddSource);
    private static final Column<Friendship, String> COL_OPERATOR_USER_ID =
            Column.string("operator_user_id", Friendship::getOperatorId);
    private static final Column<Friendship, Boolean> COL_IS_PINNED =
            Column.bool("is_pinned", Friendship::isPinned);
    private static final Column<Friendship, String> COL_EX = Column.string("ex", Friendship::getEx);
    private static final Column<Friendship, Long> COL_CREATED_AT = Column.int64("created_at", Friendship::getCreatedAt);

    private static final TableSpec<Friendship> TABLE = TableSpec.<Friendship>builder("im_friendship")
            .pk(COL_OWNER_USER_ID)
            .pk(COL_FRIEND_USER_ID)
            .column(COL_REMARK)
            .column(COL_ADD_SOURCE)
            .column(COL_OPERATOR_USER_ID)
            .column(COL_IS_PINNED)
            .column(COL_EX)
            .column(COL_CREATED_AT)
            .rowMapper(JdbcFriendshipRepository::mapRow)
            .build();

    private static final Map<String, String> ALLOWED_COLUMNS = Map.of(
            "remark", COL_REMARK.name(),
            "addSource", COL_ADD_SOURCE.name(),
            "operatorUserId", COL_OPERATOR_USER_ID.name(),
            "operatorId", COL_OPERATOR_USER_ID.name(),
            "isPinned", COL_IS_PINNED.name(),
            "pinned", COL_IS_PINNED.name(),
            "ex", COL_EX.name(),
            "createdAt", COL_CREATED_AT.name()
    );

    private final JdbcTemplate jdbcTemplate;
    private final String upsertSql;

    public JdbcFriendshipRepository(JdbcTemplate jdbcTemplate, SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        Objects.requireNonNull(dialect, "dialect");
        this.upsertSql = dialect.upsert(
                TABLE,
                List.of(COL_REMARK, COL_ADD_SOURCE, COL_OPERATOR_USER_ID, COL_IS_PINNED, COL_EX));
    }

    @Override
    public void saveAll(List<Friendship> friendships) {
        if (friendships == null || friendships.isEmpty()) {
            return;
        }
        List<Friendship> valid = new ArrayList<>(friendships.stream()
                .filter(f -> f != null
                        && !JdbcSqlSupport.isBlank(f.getUserId())
                        && !JdbcSqlSupport.isBlank(f.getFriendId()))
                .toList());
        if (valid.isEmpty()) {
            return;
        }
        valid.sort(Comparator.comparing(Friendship::getUserId).thenComparing(Friendship::getFriendId));
        for (List<Friendship> chunk : JdbcSqlSupport.chunked(valid, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
            jdbcTemplate.batchUpdate(upsertSql, TABLE.batchSetter(chunk));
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
                TABLE.selectByPkSql(),
                TABLE.rowMapper(),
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
            String sql = TABLE.selectFromSql() + "WHERE owner_user_id = ? AND friend_user_id IN ("
                    + JdbcSqlSupport.placeholders(chunk.size()) + ")";
            List<Object> params = new ArrayList<>(chunk.size() + 1);
            params.add(ownerUserId);
            params.addAll(chunk);
            results.addAll(jdbcTemplate.query(sql, TABLE.rowMapper(), params.toArray()));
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
            String sql = TABLE.selectFromSql() + "WHERE friend_user_id = ? AND owner_user_id IN ("
                    + JdbcSqlSupport.placeholders(chunk.size()) + ")";
            List<Object> params = new ArrayList<>(chunk.size() + 1);
            params.add(friendUserId);
            params.addAll(chunk);
            results.addAll(jdbcTemplate.query(sql, TABLE.rowMapper(), params.toArray()));
        }
        return results;
    }

    @Override
    public List<Friendship> findOwnerFriends(String ownerUserId, int limit, int offset) {
        if (JdbcSqlSupport.isBlank(ownerUserId)) {
            return List.of();
        }
        int safeOffset = Math.max(0, offset);
        String sql = TABLE.selectFromSql()
                + "WHERE owner_user_id = ? ORDER BY is_pinned DESC, created_at DESC LIMIT ? OFFSET ?";
        return jdbcTemplate.query(sql, TABLE.rowMapper(), ownerUserId, limit > 0 ? limit : Integer.MAX_VALUE, safeOffset);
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

    private static Friendship mapRow(ResultSet rs, int rowNum) throws SQLException {
        String ownerUserId = COL_OWNER_USER_ID.read(rs);
        String friendUserId = COL_FRIEND_USER_ID.read(rs);
        Friendship friendship = new Friendship();
        friendship.setId(ownerUserId + ":" + friendUserId);
        friendship.setUserId(ownerUserId);
        friendship.setFriendId(friendUserId);
        friendship.setRemark(COL_REMARK.read(rs));
        friendship.setAddSource(COL_ADD_SOURCE.read(rs));
        friendship.setOperatorId(COL_OPERATOR_USER_ID.read(rs));
        friendship.setPinned(Boolean.TRUE.equals(COL_IS_PINNED.read(rs)));
        friendship.setEx(COL_EX.read(rs));
        friendship.setCreatedAt(COL_CREATED_AT.read(rs));
        return friendship;
    }
}
