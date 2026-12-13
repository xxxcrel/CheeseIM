package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.enums.GroupStatusEnum;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.enums.NeedVerificationEnum;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import com.cheeseocean.im.storage.jdbc.table.Column;
import com.cheeseocean.im.storage.jdbc.table.TableSpec;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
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

    private static final Column<Group, String> COL_GROUP_ID = Column.string("group_id", Group::getGroupId);
    private static final Column<Group, String> COL_GROUP_NAME = Column.string("group_name", Group::getGroupName);
    private static final Column<Group, String> COL_NOTIFICATION = Column.string("notification", Group::getNotification);
    private static final Column<Group, String> COL_INTRODUCTION = Column.string("introduction", Group::getIntroduction);
    private static final Column<Group, String> COL_AVATAR_URL = Column.string("avatar_url", Group::getAvatarUrl);
    private static final Column<Group, String> COL_EX = Column.string("ex", Group::getEx);
    private static final Column<Group, Integer> COL_STATUS = Column.int32(
            "status", g -> g.getStatus() != null ? g.getStatus().getCode() : GroupStatusEnum.NORMAL.getCode());
    private static final Column<Group, String> COL_CREATOR_USER_ID =
            Column.string("creator_user_id", Group::getCreatorUserId);
    private static final Column<Group, Integer> COL_GROUP_TYPE = Column.int32(
            "group_type",
            g -> g.getGroupType() != null ? g.getGroupType().getCode() : GroupTypeEnum.NORMAL_GROUP.getCode());
    private static final Column<Group, Integer> COL_NEED_VERIFICATION = Column.int32(
            "need_verification",
            g -> g.getNeedVerification() != null ? g.getNeedVerification().getCode() : 0);
    private static final Column<Group, Integer> COL_LOOK_MEMBER_INFO =
            Column.int32("look_member_info", Group::getLookMemberInfo);
    private static final Column<Group, Integer> COL_APPLY_MEMBER_FRIEND =
            Column.int32("apply_member_friend", Group::getApplyMemberFriend);
    private static final Column<Group, Long> COL_NOTIFICATION_UPDATE_TIME =
            Column.int64("notification_update_time", Group::getNotificationUpdateTime);
    private static final Column<Group, String> COL_NOTIFICATION_USER_ID =
            Column.string("notification_user_id", Group::getNotificationUserId);
    private static final Column<Group, Long> COL_MEMBERSHIP_VERSION =
            Column.int64("membership_version", Group::getMembershipVersion);
    private static final Column<Group, Long> COL_CREATE_TIME = Column.int64("create_time", Group::getCreateTime);

    private static final TableSpec<Group> TABLE = TableSpec.<Group>builder("im_group")
            .pk(COL_GROUP_ID)
            .column(COL_GROUP_NAME)
            .column(COL_NOTIFICATION)
            .column(COL_INTRODUCTION)
            .column(COL_AVATAR_URL)
            .column(COL_EX)
            .column(COL_STATUS)
            .column(COL_CREATOR_USER_ID)
            .column(COL_GROUP_TYPE)
            .column(COL_NEED_VERIFICATION)
            .column(COL_LOOK_MEMBER_INFO)
            .column(COL_APPLY_MEMBER_FRIEND)
            .column(COL_NOTIFICATION_UPDATE_TIME)
            .column(COL_NOTIFICATION_USER_ID)
            .column(COL_MEMBERSHIP_VERSION)
            .column(COL_CREATE_TIME)
            .rowMapper(JdbcGroupRepository::mapRow)
            .build();

    private static final Map<String, String> ALLOWED_COLUMNS = Map.ofEntries(
            Map.entry("groupName", COL_GROUP_NAME.name()),
            Map.entry("notification", COL_NOTIFICATION.name()),
            Map.entry("introduction", COL_INTRODUCTION.name()),
            Map.entry("avatarUrl", COL_AVATAR_URL.name()),
            Map.entry("faceUrl", COL_AVATAR_URL.name()),
            Map.entry("ex", COL_EX.name()),
            Map.entry("status", COL_STATUS.name()),
            Map.entry("creatorUserId", COL_CREATOR_USER_ID.name()),
            Map.entry("groupType", COL_GROUP_TYPE.name()),
            Map.entry("needVerification", COL_NEED_VERIFICATION.name()),
            Map.entry("lookMemberInfo", COL_LOOK_MEMBER_INFO.name()),
            Map.entry("applyMemberFriend", COL_APPLY_MEMBER_FRIEND.name()),
            Map.entry("notificationUpdateTime", COL_NOTIFICATION_UPDATE_TIME.name()),
            Map.entry("notificationUserId", COL_NOTIFICATION_USER_ID.name()),
            Map.entry("membershipVersion", COL_MEMBERSHIP_VERSION.name()),
            Map.entry("createTime", COL_CREATE_TIME.name())
    );

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final String upsertSql;

    public JdbcGroupRepository(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
        Objects.requireNonNull(dialect, "dialect");
        this.upsertSql = dialect.upsert(
                TABLE,
                List.of(COL_GROUP_NAME, COL_NOTIFICATION, COL_INTRODUCTION, COL_AVATAR_URL, COL_EX, COL_STATUS,
                        COL_CREATOR_USER_ID, COL_GROUP_TYPE, COL_NEED_VERIFICATION, COL_LOOK_MEMBER_INFO,
                        COL_APPLY_MEMBER_FRIEND, COL_NOTIFICATION_UPDATE_TIME, COL_NOTIFICATION_USER_ID));
    }

    @Override
    public Optional<Group> findById(String groupId) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return Optional.empty();
        }
        List<Group> rows = jdbcTemplate.query(TABLE.selectByPkSql(), TABLE.rowMapper(), groupId);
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
            String sql = TABLE.selectFromSql() + "WHERE group_id IN (" + JdbcSqlSupport.placeholders(chunk.size()) + ")";
            results.addAll(jdbcTemplate.query(sql, TABLE.rowMapper(), chunk.toArray()));
        }
        return results;
    }

    @Override
    public void saveAll(List<Group> groups) {
        if (groups == null || groups.isEmpty()) {
            return;
        }
        List<Group> valid = new ArrayList<>(groups.stream()
                .filter(g -> g != null && !JdbcSqlSupport.isBlank(g.getGroupId()))
                .toList());
        if (valid.isEmpty()) {
            return;
        }
        valid.sort(Comparator.comparing(Group::getGroupId));
        for (List<Group> chunk : JdbcSqlSupport.chunked(valid, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
            jdbcTemplate.batchUpdate(upsertSql, TABLE.batchSetter(chunk));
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
        return JdbcSqlSupport.executeWithDeadlockRetry(() -> {
            Long version = transactionTemplate.execute(status -> {
                int updated = jdbcTemplate.update(
                        "UPDATE im_group SET membership_version = membership_version + 1 WHERE group_id = ? AND membership_version > 0",
                        groupId);
                if (updated == 0) {
                    return 0L;
                }
                Long current = jdbcTemplate.queryForObject(
                        "SELECT membership_version FROM im_group WHERE group_id = ?",
                        Long.class,
                        groupId);
                return current == null ? 0L : current;
            });
            return version == null ? 0L : version;
        });
    }

    @Override
    public List<Group> pageByKeyword(String keyword, int limit, int offset) {
        int pageSize = pageSize(limit);
        int safeOffset = Math.max(0, offset);
        if (JdbcSqlSupport.isBlank(keyword)) {
            String sql = TABLE.selectFromSql() + "WHERE status <> ? ORDER BY create_time DESC LIMIT ? OFFSET ?";
            return jdbcTemplate.query(sql, TABLE.rowMapper(), GroupStatusEnum.DISBANDED.getCode(), pageSize, safeOffset);
        }
        String sql = TABLE.selectFromSql()
                + "WHERE status <> ? AND LOWER(group_name) LIKE ? ESCAPE '\\' ORDER BY create_time DESC LIMIT ? OFFSET ?";
        return jdbcTemplate.query(
                sql,
                TABLE.rowMapper(),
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
        if (validIds.size() <= JdbcSqlSupport.IN_CLAUSE_CHUNK_SIZE) {
            String sql = "SELECT group_id FROM im_group WHERE status <> ? AND group_id IN ("
                    + JdbcSqlSupport.placeholders(validIds.size())
                    + ") ORDER BY group_name ASC, create_time ASC";
            List<Object> params = new ArrayList<>(validIds.size() + 1);
            params.add(GroupStatusEnum.DISBANDED.getCode());
            params.addAll(validIds);
            return jdbcTemplate.query(sql, (rs, rowNum) -> rs.getString(1), params.toArray());
        }
        List<Group> loaded = new ArrayList<>(validIds.size());
        for (List<String> chunk : JdbcSqlSupport.chunked(validIds)) {
            String sql = TABLE.selectFromSql() + "WHERE status <> ? AND group_id IN ("
                    + JdbcSqlSupport.placeholders(chunk.size()) + ")";
            List<Object> params = new ArrayList<>(chunk.size() + 1);
            params.add(GroupStatusEnum.DISBANDED.getCode());
            params.addAll(chunk);
            loaded.addAll(jdbcTemplate.query(sql, TABLE.rowMapper(), params.toArray()));
        }
        loaded.sort(Comparator.comparing(Group::getGroupName, Comparator.nullsFirst(String::compareTo))
                .thenComparingLong(Group::getCreateTime));
        return loaded.stream().map(Group::getGroupId).toList();
    }

    @Override
    public List<Group> pageJoinedGroups(List<String> groupIds, String keyword, int limit, int offset) {
        List<String> validIds = JdbcSqlSupport.distinctNonBlank(groupIds);
        if (validIds.isEmpty()) {
            return new ArrayList<>();
        }
        int pageSize = pageSize(limit);
        int safeOffset = Math.max(0, offset);
        if (validIds.size() <= JdbcSqlSupport.IN_CLAUSE_CHUNK_SIZE) {
            StringBuilder sql = new StringBuilder(TABLE.selectFromSql())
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
            return jdbcTemplate.query(sql.toString(), TABLE.rowMapper(), params.toArray());
        }
        List<Group> loaded = new ArrayList<>();
        for (List<String> chunk : JdbcSqlSupport.chunked(validIds)) {
            StringBuilder sql = new StringBuilder(TABLE.selectFromSql())
                    .append("WHERE status <> ? AND group_id IN (")
                    .append(JdbcSqlSupport.placeholders(chunk.size()))
                    .append(") ");
            List<Object> params = new ArrayList<>(chunk.size() + 2);
            params.add(GroupStatusEnum.DISBANDED.getCode());
            params.addAll(chunk);
            if (!JdbcSqlSupport.isBlank(keyword)) {
                sql.append("AND LOWER(group_name) LIKE ? ESCAPE '\\' ");
                params.add(JdbcSqlSupport.containsLikePattern(keyword));
            }
            loaded.addAll(jdbcTemplate.query(sql.toString(), TABLE.rowMapper(), params.toArray()));
        }
        loaded.sort(Comparator.comparing(Group::getGroupName, Comparator.nullsFirst(String::compareTo))
                .thenComparingLong(Group::getCreateTime));
        if (safeOffset >= loaded.size()) {
            return new ArrayList<>();
        }
        return new ArrayList<>(loaded.subList(safeOffset, Math.min(loaded.size(), safeOffset + pageSize)));
    }

    private static Group mapRow(ResultSet rs, int rowNum) throws SQLException {
        Group group = new Group();
        group.setGroupId(COL_GROUP_ID.read(rs));
        group.setGroupName(COL_GROUP_NAME.read(rs));
        group.setNotification(COL_NOTIFICATION.read(rs));
        group.setIntroduction(COL_INTRODUCTION.read(rs));
        group.setAvatarUrl(COL_AVATAR_URL.read(rs));
        group.setEx(COL_EX.read(rs));
        group.setStatus(GroupStatusEnum.fromCode(COL_STATUS.read(rs)));
        group.setCreatorUserId(COL_CREATOR_USER_ID.read(rs));
        group.setGroupType(GroupTypeEnum.fromCode(COL_GROUP_TYPE.read(rs)));
        group.setNeedVerification(NeedVerificationEnum.fromCode(COL_NEED_VERIFICATION.read(rs)));
        group.setLookMemberInfo(COL_LOOK_MEMBER_INFO.read(rs));
        group.setApplyMemberFriend(COL_APPLY_MEMBER_FRIEND.read(rs));
        group.setNotificationUpdateTime(COL_NOTIFICATION_UPDATE_TIME.read(rs));
        group.setNotificationUserId(COL_NOTIFICATION_USER_ID.read(rs));
        group.setMembershipVersion(COL_MEMBERSHIP_VERSION.read(rs));
        group.setCreateTime(COL_CREATE_TIME.read(rs));
        return group;
    }

    private static int pageSize(int limit) {
        return Math.max(1, limit <= 0 ? 50 : limit);
    }
}
