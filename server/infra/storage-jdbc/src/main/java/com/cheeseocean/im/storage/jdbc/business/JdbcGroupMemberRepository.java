package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.GroupMember;
import com.cheeseocean.im.common.api.enums.GroupMemberRoleEnum;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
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
import java.util.Optional;

/**
 * {@link GroupMemberRepository} 的关系型共享 JDBC 实现。
 *
 * @author xxxcrel
 */
public class JdbcGroupMemberRepository implements GroupMemberRepository {

    private static final Column<GroupMember, String> COL_GROUP_ID =
            Column.string("group_id", GroupMember::getGroupId);
    private static final Column<GroupMember, String> COL_USER_ID = Column.string("user_id", GroupMember::getUserId);
    private static final Column<GroupMember, String> COL_NICKNAME =
            Column.string("nickname", GroupMember::getNickname);
    private static final Column<GroupMember, String> COL_AVATAR_URL =
            Column.string("avatar_url", GroupMember::getAvatarUrl);
    private static final Column<GroupMember, Integer> COL_ROLE_LEVEL = Column.int32(
            "role_level",
            m -> m.getRoleLevel() != null ? m.getRoleLevel().getCode() : GroupMemberRoleEnum.MEMBER.getCode());
    private static final Column<GroupMember, Integer> COL_JOIN_SOURCE =
            Column.int32("join_source", GroupMember::getJoinSource);
    private static final Column<GroupMember, String> COL_INVITER_USER_ID =
            Column.string("inviter_user_id", GroupMember::getInviterUserId);
    private static final Column<GroupMember, String> COL_OPERATOR_USER_ID =
            Column.string("operator_user_id", GroupMember::getOperatorUserId);
    private static final Column<GroupMember, Long> COL_MUTE_END_TIME =
            Column.int64("mute_end_time", GroupMember::getMuteEndTime);
    private static final Column<GroupMember, String> COL_EX = Column.string("ex", GroupMember::getEx);
    private static final Column<GroupMember, Long> COL_JOIN_TIME = Column.int64("join_time", GroupMember::getJoinTime);

    private static final TableSpec<GroupMember> TABLE = TableSpec.<GroupMember>builder("im_group_member")
            .pk(COL_GROUP_ID)
            .pk(COL_USER_ID)
            .column(COL_NICKNAME)
            .column(COL_AVATAR_URL)
            .column(COL_ROLE_LEVEL)
            .column(COL_JOIN_SOURCE)
            .column(COL_INVITER_USER_ID)
            .column(COL_OPERATOR_USER_ID)
            .column(COL_MUTE_END_TIME)
            .column(COL_EX)
            .column(COL_JOIN_TIME)
            .rowMapper(JdbcGroupMemberRepository::mapRow)
            .build();

    private static final Map<String, String> ALLOWED_COLUMNS = Map.ofEntries(
            Map.entry("nickname", COL_NICKNAME.name()),
            Map.entry("avatarUrl", COL_AVATAR_URL.name()),
            Map.entry("faceUrl", COL_AVATAR_URL.name()),
            Map.entry("roleLevel", COL_ROLE_LEVEL.name()),
            Map.entry("joinSource", COL_JOIN_SOURCE.name()),
            Map.entry("inviterUserId", COL_INVITER_USER_ID.name()),
            Map.entry("operatorUserId", COL_OPERATOR_USER_ID.name()),
            Map.entry("muteEndTime", COL_MUTE_END_TIME.name()),
            Map.entry("ex", COL_EX.name()),
            Map.entry("joinTime", COL_JOIN_TIME.name())
    );

    private final JdbcTemplate jdbcTemplate;
    private final String upsertSql;

    public JdbcGroupMemberRepository(JdbcTemplate jdbcTemplate, SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        Objects.requireNonNull(dialect, "dialect");
        this.upsertSql = dialect.upsert(
                TABLE,
                List.of(COL_NICKNAME, COL_AVATAR_URL, COL_ROLE_LEVEL, COL_JOIN_SOURCE,
                        COL_INVITER_USER_ID, COL_OPERATOR_USER_ID, COL_MUTE_END_TIME, COL_EX));
    }

    @Override
    public Optional<GroupMember> findByGroupAndUser(String groupId, String userId) {
        if (JdbcSqlSupport.isBlank(groupId) || JdbcSqlSupport.isBlank(userId)) {
            return Optional.empty();
        }
        List<GroupMember> rows = jdbcTemplate.query(
                TABLE.selectByPkSql(),
                TABLE.rowMapper(),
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
                TABLE.selectFromSql() + "WHERE group_id = ? AND role_level = ? LIMIT 1",
                TABLE.rowMapper(),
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
                TABLE.selectFromSql() + "WHERE group_id = ? ORDER BY role_level DESC, join_time ASC",
                TABLE.rowMapper(),
                groupId);
    }

    @Override
    public List<GroupMember> find(String groupId, List<String> userIds) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return new ArrayList<>();
        }
        List<String> validUsers = JdbcSqlSupport.distinctNonBlank(userIds);
        if (validUsers.isEmpty()) {
            return new ArrayList<>(jdbcTemplate.query(
                    TABLE.selectFromSql() + "WHERE group_id = ?", TABLE.rowMapper(), groupId));
        }
        List<GroupMember> results = new ArrayList<>(validUsers.size());
        for (List<String> chunk : JdbcSqlSupport.chunked(validUsers)) {
            String sql = TABLE.selectFromSql() + "WHERE group_id = ? AND user_id IN ("
                    + JdbcSqlSupport.placeholders(chunk.size()) + ")";
            List<Object> params = new ArrayList<>(chunk.size() + 1);
            params.add(groupId);
            params.addAll(chunk);
            results.addAll(jdbcTemplate.query(sql, TABLE.rowMapper(), params.toArray()));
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
            return new ArrayList<>(jdbcTemplate.query(
                    TABLE.selectFromSql() + "WHERE user_id = ?", TABLE.rowMapper(), userId));
        }
        List<GroupMember> results = new ArrayList<>(validGroups.size());
        for (List<String> chunk : JdbcSqlSupport.chunked(validGroups)) {
            String sql = TABLE.selectFromSql() + "WHERE user_id = ? AND group_id IN ("
                    + JdbcSqlSupport.placeholders(chunk.size()) + ")";
            List<Object> params = new ArrayList<>(chunk.size() + 1);
            params.add(userId);
            params.addAll(chunk);
            results.addAll(jdbcTemplate.query(sql, TABLE.rowMapper(), params.toArray()));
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
                TABLE.selectFromSql() + "WHERE group_id = ? AND role_level = ?",
                TABLE.rowMapper(),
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
            String sql = TABLE.selectFromSql()
                    + "WHERE group_id = ? ORDER BY role_level DESC, join_time ASC LIMIT ? OFFSET ?";
            return new ArrayList<>(jdbcTemplate.query(sql, TABLE.rowMapper(), groupId, pageSize, safeOffset));
        }
        String sql = TABLE.selectFromSql()
                + "WHERE group_id = ? AND LOWER(nickname) LIKE ? ESCAPE '\\' "
                + "ORDER BY role_level DESC, join_time ASC LIMIT ? OFFSET ?";
        return new ArrayList<>(jdbcTemplate.query(
                sql,
                TABLE.rowMapper(),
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
        List<GroupMember> valid = new ArrayList<>(members.stream()
                .filter(m -> m != null
                        && !JdbcSqlSupport.isBlank(m.getGroupId())
                        && !JdbcSqlSupport.isBlank(m.getUserId()))
                .toList());
        if (valid.isEmpty()) {
            return;
        }
        valid.sort(Comparator.comparing(GroupMember::getGroupId).thenComparing(GroupMember::getUserId));
        for (List<GroupMember> chunk : JdbcSqlSupport.chunked(valid, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
            jdbcTemplate.batchUpdate(upsertSql, TABLE.batchSetter(chunk));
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
        jdbcTemplate.update(TABLE.deleteByPkSql(), groupId, userId);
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

    private static GroupMember mapRow(ResultSet rs, int rowNum) throws SQLException {
        String groupId = COL_GROUP_ID.read(rs);
        String userId = COL_USER_ID.read(rs);
        GroupMember member = new GroupMember();
        member.setId(groupId + ":" + userId);
        member.setGroupId(groupId);
        member.setUserId(userId);
        member.setNickname(COL_NICKNAME.read(rs));
        member.setAvatarUrl(COL_AVATAR_URL.read(rs));
        member.setRoleLevel(GroupMemberRoleEnum.fromCode(COL_ROLE_LEVEL.read(rs)));
        member.setJoinSource(COL_JOIN_SOURCE.read(rs));
        member.setInviterUserId(COL_INVITER_USER_ID.read(rs));
        member.setOperatorUserId(COL_OPERATOR_USER_ID.read(rs));
        member.setMuteEndTime(COL_MUTE_END_TIME.read(rs));
        member.setEx(COL_EX.read(rs));
        member.setJoinTime(COL_JOIN_TIME.read(rs));
        return member;
    }
}
