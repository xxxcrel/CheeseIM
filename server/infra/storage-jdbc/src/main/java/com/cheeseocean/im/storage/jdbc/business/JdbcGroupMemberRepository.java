package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.GroupMember;
import com.cheeseocean.im.common.api.enums.GroupMemberRoleEnum;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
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
 * {@link GroupMemberRepository} 的关系型共享 JDBC 实现。
 *
 * @author xxxcrel
 */
public class JdbcGroupMemberRepository implements GroupMemberRepository {

    private static final String SELECT_COLUMNS = """
            SELECT group_id, user_id, nickname, avatar_url, role_level, join_source,
                   inviter_user_id, operator_user_id, mute_end_time, ex, join_time
            FROM im_group_member
            """;

    private static final Map<String, String> ALLOWED_COLUMNS = Map.ofEntries(
            Map.entry("nickname", "nickname"),
            Map.entry("avatarUrl", "avatar_url"),
            Map.entry("faceUrl", "avatar_url"),
            Map.entry("roleLevel", "role_level"),
            Map.entry("joinSource", "join_source"),
            Map.entry("inviterUserId", "inviter_user_id"),
            Map.entry("operatorUserId", "operator_user_id"),
            Map.entry("muteEndTime", "mute_end_time"),
            Map.entry("ex", "ex"),
            Map.entry("joinTime", "join_time")
    );

    private final JdbcTemplate jdbcTemplate;
    private final SqlDialect dialect;
    private final RowMapper<GroupMember> rowMapper;

    public JdbcGroupMemberRepository(JdbcTemplate jdbcTemplate, SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        this.rowMapper = this::mapRow;
    }

    @Override
    public Optional<GroupMember> findByGroupAndUser(String groupId, String userId) {
        if (JdbcSqlSupport.isBlank(groupId) || JdbcSqlSupport.isBlank(userId)) {
            return Optional.empty();
        }
        List<GroupMember> rows = jdbcTemplate.query(
                SELECT_COLUMNS + "WHERE group_id = ? AND user_id = ?",
                rowMapper,
                groupId,
                userId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public Optional<GroupMember> findOwner(String groupId) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return Optional.empty();
        }
        List<GroupMember> rows = jdbcTemplate.query(
                SELECT_COLUMNS + "WHERE group_id = ? AND role_level = ? LIMIT 1",
                rowMapper,
                groupId,
                GroupMemberRoleEnum.OWNER.getCode());
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public List<GroupMember> findByGroupId(String groupId) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return List.of();
        }
        return jdbcTemplate.query(
                SELECT_COLUMNS + "WHERE group_id = ? ORDER BY role_level DESC, join_time ASC",
                rowMapper,
                groupId);
    }

    @Override
    public List<GroupMember> find(String groupId, List<String> userIds) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return new ArrayList<>();
        }
        List<String> validUsers = JdbcSqlSupport.distinctNonBlank(userIds);
        if (validUsers.isEmpty()) {
            return new ArrayList<>(jdbcTemplate.query(SELECT_COLUMNS + "WHERE group_id = ?", rowMapper, groupId));
        }
        List<GroupMember> results = new ArrayList<>(validUsers.size());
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
    public List<GroupMember> findInGroups(String userId, List<String> groupIds) {
        if (JdbcSqlSupport.isBlank(userId)) {
            return new ArrayList<>();
        }
        List<String> validGroups = JdbcSqlSupport.distinctNonBlank(groupIds);
        if (validGroups.isEmpty()) {
            return new ArrayList<>(jdbcTemplate.query(SELECT_COLUMNS + "WHERE user_id = ?", rowMapper, userId));
        }
        List<GroupMember> results = new ArrayList<>(validGroups.size());
        for (List<String> chunk : JdbcSqlSupport.chunked(validGroups)) {
            String sql = SELECT_COLUMNS + "WHERE user_id = ? AND group_id IN ("
                    + JdbcSqlSupport.placeholders(chunk.size()) + ")";
            List<Object> params = new ArrayList<>(chunk.size() + 1);
            params.add(userId);
            params.addAll(chunk);
            results.addAll(jdbcTemplate.query(sql, rowMapper, params.toArray()));
        }
        return results;
    }

    @Override
    public List<String> findGroupIdsByUserId(String userId) {
        if (JdbcSqlSupport.isBlank(userId)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(jdbcTemplate.query(
                "SELECT group_id FROM im_group_member WHERE user_id = ? ORDER BY role_level DESC, join_time ASC",
                (rs, rowNum) -> rs.getString(1),
                userId));
    }

    @Override
    public List<String> findManagedGroupIds(String userId) {
        if (JdbcSqlSupport.isBlank(userId)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(jdbcTemplate.query(
                "SELECT group_id FROM im_group_member WHERE user_id = ? AND role_level IN (?, ?)",
                (rs, rowNum) -> rs.getString(1),
                userId,
                GroupMemberRoleEnum.OWNER.getCode(),
                GroupMemberRoleEnum.ADMIN.getCode()));
    }

    @Override
    public List<GroupMember> findByGroupIdAndRole(String groupId, int roleLevel) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(jdbcTemplate.query(
                SELECT_COLUMNS + "WHERE group_id = ? AND role_level = ?",
                rowMapper,
                groupId,
                roleLevel));
    }

    @Override
    public List<String> findRoleUserIds(String groupId, int roleLevel) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(jdbcTemplate.query(
                "SELECT user_id FROM im_group_member WHERE group_id = ? AND role_level = ?",
                (rs, rowNum) -> rs.getString(1),
                groupId,
                roleLevel));
    }

    @Override
    public List<String> findMemberUserIds(String groupId) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(jdbcTemplate.query(
                "SELECT user_id FROM im_group_member WHERE group_id = ? ORDER BY role_level DESC, join_time ASC",
                (rs, rowNum) -> rs.getString(1),
                groupId));
    }

    @Override
    public List<GroupMember> searchMembers(String keyword, String groupId, int limit, int offset) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return new ArrayList<>();
        }
        int pageSize = Math.max(1, limit <= 0 ? 50 : limit);
        int safeOffset = Math.max(0, offset);
        if (JdbcSqlSupport.isBlank(keyword)) {
            String sql = SELECT_COLUMNS
                    + "WHERE group_id = ? ORDER BY role_level DESC, join_time ASC LIMIT ? OFFSET ?";
            return new ArrayList<>(jdbcTemplate.query(sql, rowMapper, groupId, pageSize, safeOffset));
        }
        String sql = SELECT_COLUMNS
                + "WHERE group_id = ? AND LOWER(nickname) LIKE ? ESCAPE '\\' "
                + "ORDER BY role_level DESC, join_time ASC LIMIT ? OFFSET ?";
        return new ArrayList<>(jdbcTemplate.query(
                sql,
                rowMapper,
                groupId,
                JdbcSqlSupport.containsLikePattern(keyword),
                pageSize,
                safeOffset));
    }

    @Override
    public boolean existsByGroupAndUser(String groupId, String userId) {
        if (JdbcSqlSupport.isBlank(groupId) || JdbcSqlSupport.isBlank(userId)) {
            return false;
        }
        Integer found = jdbcTemplate.query(
                "SELECT 1 FROM im_group_member WHERE group_id = ? AND user_id = ? LIMIT 1",
                rs -> rs.next() ? 1 : null,
                groupId,
                userId);
        return found != null;
    }

    @Override
    public long countByGroupId(String groupId) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return 0L;
        }
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM im_group_member WHERE group_id = ?",
                Long.class,
                groupId);
        return count == null ? 0L : count;
    }

    @Override
    public void saveAll(List<GroupMember> members) {
        if (members == null || members.isEmpty()) {
            return;
        }
        List<GroupMember> valid = members.stream()
                .filter(m -> m != null
                        && !JdbcSqlSupport.isBlank(m.getGroupId())
                        && !JdbcSqlSupport.isBlank(m.getUserId()))
                .toList();
        if (valid.isEmpty()) {
            return;
        }
        int[] counts = jdbcTemplate.batchUpdate(dialect.insertGroupMemberIgnoreSql(), new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                GroupMember m = valid.get(i);
                ps.setString(1, m.getGroupId());
                ps.setString(2, m.getUserId());
                ps.setString(3, m.getNickname());
                ps.setString(4, m.getAvatarUrl());
                ps.setInt(5, m.getRoleLevel() != null ? m.getRoleLevel().getCode() : GroupMemberRoleEnum.MEMBER.getCode());
                ps.setInt(6, m.getJoinSource());
                ps.setString(7, m.getInviterUserId());
                ps.setString(8, m.getOperatorUserId());
                ps.setLong(9, m.getMuteEndTime());
                ps.setString(10, m.getEx());
                ps.setLong(11, m.getJoinTime());
            }

            @Override
            public int getBatchSize() {
                return valid.size();
            }
        });
        List<GroupMember> toUpdate = JdbcSqlSupport.filterNotInserted(valid, counts);
        if (!toUpdate.isEmpty()) {
            jdbcTemplate.batchUpdate(
                    """
                    UPDATE im_group_member
                    SET nickname = ?, avatar_url = ?, role_level = ?, join_source = ?,
                        inviter_user_id = ?, operator_user_id = ?, mute_end_time = ?, ex = ?
                    WHERE group_id = ? AND user_id = ?
                    """,
                    new BatchPreparedStatementSetter() {
                        @Override
                        public void setValues(PreparedStatement ps, int i) throws SQLException {
                            GroupMember m = toUpdate.get(i);
                            ps.setString(1, m.getNickname());
                            ps.setString(2, m.getAvatarUrl());
                            ps.setInt(3, m.getRoleLevel() != null
                                    ? m.getRoleLevel().getCode() : GroupMemberRoleEnum.MEMBER.getCode());
                            ps.setInt(4, m.getJoinSource());
                            ps.setString(5, m.getInviterUserId());
                            ps.setString(6, m.getOperatorUserId());
                            ps.setLong(7, m.getMuteEndTime());
                            ps.setString(8, m.getEx());
                            ps.setString(9, m.getGroupId());
                            ps.setString(10, m.getUserId());
                        }

                        @Override
                        public int getBatchSize() {
                            return toUpdate.size();
                        }
                    });
        }
    }

    @Override
    public void updateFields(String groupId, String userId, Map<String, Object> fields) {
        if (JdbcSqlSupport.isBlank(groupId) || JdbcSqlSupport.isBlank(userId)
                || fields == null || fields.isEmpty()) {
            return;
        }
        JdbcSqlSupport.DynamicSetClause setClause = JdbcSqlSupport.buildDynamicSet(fields, ALLOWED_COLUMNS);
        if (setClause.sql().isEmpty()) {
            return;
        }
        List<Object> params = new ArrayList<>(setClause.params());
        params.add(groupId);
        params.add(userId);
        jdbcTemplate.update(
                "UPDATE im_group_member SET " + setClause.sql() + " WHERE group_id = ? AND user_id = ?",
                params.toArray());
    }

    @Override
    public void updateRoleLevel(String groupId, String userId, int roleLevel) {
        if (JdbcSqlSupport.isBlank(groupId) || JdbcSqlSupport.isBlank(userId)) {
            return;
        }
        jdbcTemplate.update(
                "UPDATE im_group_member SET role_level = ? WHERE group_id = ? AND user_id = ?",
                roleLevel,
                groupId,
                userId);
    }

    @Override
    public void remove(String groupId, String userId) {
        if (JdbcSqlSupport.isBlank(groupId) || JdbcSqlSupport.isBlank(userId)) {
            return;
        }
        jdbcTemplate.update("DELETE FROM im_group_member WHERE group_id = ? AND user_id = ?", groupId, userId);
    }

    @Override
    public void removeAll(String groupId, List<String> userIds) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return;
        }
        List<String> validUsers = JdbcSqlSupport.distinctNonBlank(userIds);
        if (validUsers.isEmpty()) {
            jdbcTemplate.update("DELETE FROM im_group_member WHERE group_id = ?", groupId);
            return;
        }
        for (List<String> chunk : JdbcSqlSupport.chunked(validUsers)) {
            String sql = "DELETE FROM im_group_member WHERE group_id = ? AND user_id IN ("
                    + JdbcSqlSupport.placeholders(chunk.size()) + ")";
            List<Object> params = new ArrayList<>(chunk.size() + 1);
            params.add(groupId);
            params.addAll(chunk);
            jdbcTemplate.update(sql, params.toArray());
        }
    }

    private GroupMember mapRow(ResultSet rs, int rowNum) throws SQLException {
        String groupId = rs.getString("group_id");
        String userId = rs.getString("user_id");
        GroupMember member = new GroupMember();
        member.setId(groupId + ":" + userId);
        member.setGroupId(groupId);
        member.setUserId(userId);
        member.setNickname(rs.getString("nickname"));
        member.setAvatarUrl(rs.getString("avatar_url"));
        member.setRoleLevel(GroupMemberRoleEnum.fromCode(rs.getInt("role_level")));
        member.setJoinSource(rs.getInt("join_source"));
        member.setInviterUserId(rs.getString("inviter_user_id"));
        member.setOperatorUserId(rs.getString("operator_user_id"));
        member.setMuteEndTime(rs.getLong("mute_end_time"));
        member.setEx(rs.getString("ex"));
        member.setJoinTime(rs.getLong("join_time"));
        return member;
    }
}
