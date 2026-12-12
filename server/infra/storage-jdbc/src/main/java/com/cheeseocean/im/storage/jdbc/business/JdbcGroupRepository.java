package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.enums.GroupStatusEnum;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.enums.NeedVerificationEnum;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * {@link GroupRepository} 的关系型共享 JDBC 实现。
 *
 * @author xxxcrel
 */
public class JdbcGroupRepository implements GroupRepository {

    private static final String SELECT_COLUMNS = """
            SELECT group_id, group_name, notification, introduction, avatar_url, ex, status,
                   creator_user_id, group_type, need_verification, look_member_info, apply_member_friend,
                   notification_update_time, notification_user_id, membership_version, create_time
            FROM im_group
            """;

    private static final Map<String, String> ALLOWED_COLUMNS = Map.ofEntries(
            Map.entry("groupName", "group_name"),
            Map.entry("notification", "notification"),
            Map.entry("introduction", "introduction"),
            Map.entry("avatarUrl", "avatar_url"),
            Map.entry("faceUrl", "avatar_url"),
            Map.entry("ex", "ex"),
            Map.entry("status", "status"),
            Map.entry("creatorUserId", "creator_user_id"),
            Map.entry("groupType", "group_type"),
            Map.entry("needVerification", "need_verification"),
            Map.entry("lookMemberInfo", "look_member_info"),
            Map.entry("applyMemberFriend", "apply_member_friend"),
            Map.entry("notificationUpdateTime", "notification_update_time"),
            Map.entry("notificationUserId", "notification_user_id"),
            Map.entry("membershipVersion", "membership_version"),
            Map.entry("createTime", "create_time")
    );

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final SqlDialect dialect;
    private final RowMapper<Group> rowMapper;

    public JdbcGroupRepository(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        this.rowMapper = this::mapRow;
    }

    @Override
    public Optional<Group> findById(String groupId) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return Optional.empty();
        }
        List<Group> rows = jdbcTemplate.query(SELECT_COLUMNS + "WHERE group_id = ?", rowMapper, groupId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public List<Group> findByIds(List<String> groupIds) {
        List<String> validIds = JdbcSqlSupport.distinctNonBlank(groupIds);
        if (validIds.isEmpty()) {
            return new ArrayList<>();
        }
        List<Group> results = new ArrayList<>(validIds.size());
        for (List<String> chunk : JdbcSqlSupport.chunked(validIds)) {
            String sql = SELECT_COLUMNS + "WHERE group_id IN (" + JdbcSqlSupport.placeholders(chunk.size()) + ")";
            results.addAll(jdbcTemplate.query(sql, rowMapper, chunk.toArray()));
        }
        return results;
    }

    @Override
    public void saveAll(List<Group> groups) {
        if (groups == null || groups.isEmpty()) {
            return;
        }
        List<Group> valid = groups.stream()
                .filter(g -> g != null && !JdbcSqlSupport.isBlank(g.getGroupId()))
                .toList();
        if (valid.isEmpty()) {
            return;
        }
        int[] counts = jdbcTemplate.batchUpdate(dialect.insertGroupIgnoreSql(), new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                Group g = valid.get(i);
                ps.setString(1, g.getGroupId());
                ps.setString(2, g.getGroupName());
                ps.setString(3, g.getNotification());
                ps.setString(4, g.getIntroduction());
                ps.setString(5, g.getAvatarUrl());
                ps.setString(6, g.getEx());
                ps.setInt(7, g.getStatus() != null ? g.getStatus().getCode() : GroupStatusEnum.NORMAL.getCode());
                ps.setString(8, g.getCreatorUserId());
                ps.setInt(9, g.getGroupType() != null ? g.getGroupType().getCode() : GroupTypeEnum.NORMAL_GROUP.getCode());
                ps.setInt(10, g.getNeedVerification() != null ? g.getNeedVerification().getCode() : 0);
                ps.setInt(11, g.getLookMemberInfo());
                ps.setInt(12, g.getApplyMemberFriend());
                ps.setLong(13, g.getNotificationUpdateTime());
                ps.setString(14, g.getNotificationUserId());
                ps.setLong(15, g.getMembershipVersion());
                ps.setLong(16, g.getCreateTime());
            }

            @Override
            public int getBatchSize() {
                return valid.size();
            }
        });
        List<Group> toUpdate = JdbcSqlSupport.filterNotInserted(valid, counts);
        if (!toUpdate.isEmpty()) {
            jdbcTemplate.batchUpdate(
                    """
                    UPDATE im_group
                    SET group_name = ?, notification = ?, introduction = ?, avatar_url = ?, ex = ?,
                        status = ?, creator_user_id = ?, group_type = ?, need_verification = ?,
                        look_member_info = ?, apply_member_friend = ?, notification_update_time = ?,
                        notification_user_id = ?
                    WHERE group_id = ?
                    """,
                    new BatchPreparedStatementSetter() {
                        @Override
                        public void setValues(PreparedStatement ps, int i) throws SQLException {
                            Group g = toUpdate.get(i);
                            ps.setString(1, g.getGroupName());
                            ps.setString(2, g.getNotification());
                            ps.setString(3, g.getIntroduction());
                            ps.setString(4, g.getAvatarUrl());
                            ps.setString(5, g.getEx());
                            ps.setInt(6, g.getStatus() != null ? g.getStatus().getCode() : GroupStatusEnum.NORMAL.getCode());
                            ps.setString(7, g.getCreatorUserId());
                            ps.setInt(8, g.getGroupType() != null ? g.getGroupType().getCode() : GroupTypeEnum.NORMAL_GROUP.getCode());
                            ps.setInt(9, g.getNeedVerification() != null ? g.getNeedVerification().getCode() : 0);
                            ps.setInt(10, g.getLookMemberInfo());
                            ps.setInt(11, g.getApplyMemberFriend());
                            ps.setLong(12, g.getNotificationUpdateTime());
                            ps.setString(13, g.getNotificationUserId());
                            ps.setString(14, g.getGroupId());
                        }

                        @Override
                        public int getBatchSize() {
                            return toUpdate.size();
                        }
                    });
        }
    }

    @Override
    public void updateFields(String groupId, Map<String, Object> fields) {
        if (JdbcSqlSupport.isBlank(groupId) || fields == null || fields.isEmpty()) {
            return;
        }
        JdbcSqlSupport.DynamicSetClause setClause = JdbcSqlSupport.buildDynamicSet(fields, ALLOWED_COLUMNS);
        if (setClause.sql().isEmpty()) {
            return;
        }
        List<Object> params = new ArrayList<>(setClause.params());
        params.add(groupId);
        jdbcTemplate.update("UPDATE im_group SET " + setClause.sql() + " WHERE group_id = ?", params.toArray());
    }

    @Override
    public boolean exists(String groupId) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return false;
        }
        Integer found = jdbcTemplate.query(
                "SELECT 1 FROM im_group WHERE group_id = ? LIMIT 1",
                rs -> rs.next() ? 1 : null,
                groupId);
        return found != null;
    }

    @Override
    public void updateStatus(String groupId, int status) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return;
        }
        jdbcTemplate.update("UPDATE im_group SET status = ? WHERE group_id = ?", status, groupId);
    }

    @Override
    public boolean initializeMembershipVersion(String groupId) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return false;
        }
        return jdbcTemplate.update(
                "UPDATE im_group SET membership_version = 1 WHERE group_id = ? AND membership_version = 0",
                groupId) == 1;
    }

    @Override
    public long incrementMembershipVersion(String groupId) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return 0L;
        }
        Long version = transactionTemplate.execute(status -> {
            List<Long> rows = jdbcTemplate.query(
                    "SELECT membership_version FROM im_group WHERE group_id = ? FOR UPDATE",
                    (rs, rowNum) -> rs.getLong(1),
                    groupId);
            if (rows.isEmpty()) {
                return 0L;
            }
            long current = rows.get(0);
            if (current <= 0L) {
                return 0L;
            }
            long next = current + 1L;
            jdbcTemplate.update(
                    "UPDATE im_group SET membership_version = ? WHERE group_id = ?",
                    next,
                    groupId);
            return next;
        });
        return version == null ? 0L : version;
    }

    @Override
    public List<Group> pageByKeyword(String keyword, int limit, int offset) {
        int pageSize = pageSize(limit);
        int safeOffset = Math.max(0, offset);
        if (JdbcSqlSupport.isBlank(keyword)) {
            String sql = SELECT_COLUMNS + "WHERE status <> ? ORDER BY create_time DESC LIMIT ? OFFSET ?";
            return jdbcTemplate.query(sql, rowMapper, GroupStatusEnum.DISBANDED.getCode(), pageSize, safeOffset);
        }
        String sql = SELECT_COLUMNS
                + "WHERE status <> ? AND LOWER(group_name) LIKE ? ESCAPE '\\' ORDER BY create_time DESC LIMIT ? OFFSET ?";
        return jdbcTemplate.query(
                sql,
                rowMapper,
                GroupStatusEnum.DISBANDED.getCode(),
                JdbcSqlSupport.containsLikePattern(keyword),
                pageSize,
                safeOffset);
    }

    @Override
    public long countByKeyword(String keyword) {
        if (JdbcSqlSupport.isBlank(keyword)) {
            Long count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM im_group WHERE status <> ?",
                    Long.class,
                    GroupStatusEnum.DISBANDED.getCode());
            return count == null ? 0L : count;
        }
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM im_group WHERE status <> ? AND LOWER(group_name) LIKE ? ESCAPE '\\'",
                Long.class,
                GroupStatusEnum.DISBANDED.getCode(),
                JdbcSqlSupport.containsLikePattern(keyword));
        return count == null ? 0L : count;
    }

    @Override
    public List<String> findJoinSortedGroupIds(List<String> groupIds) {
        List<String> validIds = JdbcSqlSupport.distinctNonBlank(groupIds);
        if (validIds.isEmpty()) {
            return new ArrayList<>();
        }
        String sql = "SELECT group_id FROM im_group WHERE status <> ? AND group_id IN ("
                + JdbcSqlSupport.placeholders(validIds.size())
                + ") ORDER BY group_name ASC, create_time ASC";
        List<Object> params = new ArrayList<>(validIds.size() + 1);
        params.add(GroupStatusEnum.DISBANDED.getCode());
        params.addAll(validIds);
        return jdbcTemplate.query(sql, (rs, rowNum) -> rs.getString(1), params.toArray());
    }

    @Override
    public List<Group> pageJoinedGroups(List<String> groupIds, String keyword, int limit, int offset) {
        List<String> validIds = JdbcSqlSupport.distinctNonBlank(groupIds);
        if (validIds.isEmpty()) {
            return new ArrayList<>();
        }
        int pageSize = pageSize(limit);
        int safeOffset = Math.max(0, offset);
        StringBuilder sql = new StringBuilder(SELECT_COLUMNS)
                .append("WHERE status <> ? AND group_id IN (")
                .append(JdbcSqlSupport.placeholders(validIds.size()))
                .append(") ");
        List<Object> params = new ArrayList<>(validIds.size() + 4);
        params.add(GroupStatusEnum.DISBANDED.getCode());
        params.addAll(validIds);
        if (!JdbcSqlSupport.isBlank(keyword)) {
            sql.append("AND LOWER(group_name) LIKE ? ESCAPE '\\' ");
            params.add(JdbcSqlSupport.containsLikePattern(keyword));
        }
        sql.append("ORDER BY group_name ASC, create_time ASC LIMIT ? OFFSET ?");
        params.add(pageSize);
        params.add(safeOffset);
        return jdbcTemplate.query(sql.toString(), rowMapper, params.toArray());
    }

    private Group mapRow(ResultSet rs, int rowNum) throws SQLException {
        Group group = new Group();
        group.setGroupId(rs.getString("group_id"));
        group.setGroupName(rs.getString("group_name"));
        group.setNotification(rs.getString("notification"));
        group.setIntroduction(rs.getString("introduction"));
        group.setAvatarUrl(rs.getString("avatar_url"));
        group.setEx(rs.getString("ex"));
        group.setStatus(GroupStatusEnum.fromCode(rs.getInt("status")));
        group.setCreatorUserId(rs.getString("creator_user_id"));
        group.setGroupType(GroupTypeEnum.fromCode(rs.getInt("group_type")));
        group.setNeedVerification(NeedVerificationEnum.fromCode(rs.getInt("need_verification")));
        group.setLookMemberInfo(rs.getInt("look_member_info"));
        group.setApplyMemberFriend(rs.getInt("apply_member_friend"));
        group.setNotificationUpdateTime(rs.getLong("notification_update_time"));
        group.setNotificationUserId(rs.getString("notification_user_id"));
        group.setMembershipVersion(rs.getLong("membership_version"));
        group.setCreateTime(rs.getLong("create_time"));
        return group;
    }

    private static int pageSize(int limit) {
        return Math.max(1, limit <= 0 ? 50 : limit);
    }
}
