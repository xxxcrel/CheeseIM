package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.GroupMemberEpoch;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import com.cheeseocean.im.storage.jdbc.table.Column;
import com.cheeseocean.im.storage.jdbc.table.TableSpec;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * {@link GroupMemberEpochRepository} 的关系型共享 JDBC 实现。
 *
 * @author xxxcrel
 */
public class JdbcGroupMemberEpochRepository implements GroupMemberEpochRepository {

    private static final Column<GroupMemberEpoch, String> COL_EPOCH_ID =
            Column.string("epoch_id", GroupMemberEpoch::getEpochId);
    private static final Column<GroupMemberEpoch, String> COL_GROUP_ID =
            Column.string("group_id", GroupMemberEpoch::getGroupId);
    private static final Column<GroupMemberEpoch, String> COL_USER_ID =
            Column.string("user_id", GroupMemberEpoch::getUserId);
    private static final Column<GroupMemberEpoch, Long> COL_JOINED_VERSION =
            Column.int64("joined_version", GroupMemberEpoch::getJoinedVersion);
    private static final Column<GroupMemberEpoch, Long> COL_LEFT_VERSION_EXCLUSIVE =
            Column.int64("left_version_exclusive", GroupMemberEpoch::getLeftVersionExclusive);

    private static final TableSpec<GroupMemberEpoch> TABLE =
            TableSpec.<GroupMemberEpoch>builder("im_group_member_epoch")
                    .pk(COL_EPOCH_ID)
                    .column(COL_GROUP_ID)
                    .column(COL_USER_ID)
                    .column(COL_JOINED_VERSION)
                    .column(COL_LEFT_VERSION_EXCLUSIVE)
                    .rowMapper(JdbcGroupMemberEpochRepository::mapRow)
                    .build();

    private final JdbcTemplate jdbcTemplate;
    private final String insertIgnoreSql;

    public JdbcGroupMemberEpochRepository(JdbcTemplate jdbcTemplate, SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        Objects.requireNonNull(dialect, "dialect");
        this.insertIgnoreSql = dialect.insertIgnore(TABLE);
    }

    @Override
    public void saveBaseline(List<GroupMemberEpoch> epochs) {
        insertEpochs(epochs);
    }

    @Override
    public void openAll(List<GroupMemberEpoch> epochs) {
        insertEpochs(epochs);
    }

    private void insertEpochs(List<GroupMemberEpoch> epochs) {
        if (epochs == null || epochs.isEmpty()) {
            return;
        }
        List<GroupMemberEpoch> valid = new ArrayList<>(epochs.stream()
                .filter(e -> e != null && !JdbcSqlSupport.isBlank(e.getEpochId()))
                .toList());
        if (valid.isEmpty()) {
            return;
        }
        valid.sort(Comparator.comparing(GroupMemberEpoch::getEpochId));
        for (List<GroupMemberEpoch> chunk : JdbcSqlSupport.chunked(valid, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
            jdbcTemplate.batchUpdate(insertIgnoreSql, TABLE.batchSetter(chunk));
        }
    }

    @Override
    public void closeAll(String groupId, List<String> userIds, long leftVersionExclusive) {
        List<String> validUsers = JdbcSqlSupport.distinctNonBlank(userIds);
        if (JdbcSqlSupport.isBlank(groupId) || validUsers.isEmpty()) {
            return;
        }
        validUsers.sort(String::compareTo);
        for (List<String> chunk : JdbcSqlSupport.chunked(validUsers)) {
            String sql = "UPDATE im_group_member_epoch SET left_version_exclusive = ? "
                    + "WHERE group_id = ? AND user_id IN (" + JdbcSqlSupport.placeholders(chunk.size())
                    + ") AND left_version_exclusive = ?";
            List<Object> params = new ArrayList<>(chunk.size() + 3);
            params.add(leftVersionExclusive);
            params.add(groupId);
            params.addAll(chunk);
            params.add(Long.MAX_VALUE);
            jdbcTemplate.update(sql, params.toArray());
        }
    }

    @Override
    public List<GroupMemberEpoch> findPage(
            String groupId,
            long snapshotVersion,
            long afterJoinedVersion,
            String afterUserId,
            String afterEpochId,
            int limit) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return List.of();
        }
        int pageLimit = Math.min(2_000, Math.max(1, limit));
        String userCursor = afterUserId == null ? "" : afterUserId;
        String epochCursor = afterEpochId == null ? "" : afterEpochId;
        // 元组游标比较直接命中 idx_im_group_epoch_snapshot 复合 B-Tree range seek。
        String sql = TABLE.selectFromSql()
                + """
                WHERE group_id = ?
                  AND joined_version <= ?
                  AND left_version_exclusive > ?
                  AND (joined_version, user_id, epoch_id) > (?, ?, ?)
                ORDER BY joined_version ASC, user_id ASC, epoch_id ASC
                LIMIT ?
                """;
        return jdbcTemplate.query(
                sql,
                TABLE.rowMapper(),
                groupId,
                snapshotVersion,
                snapshotVersion,
                afterJoinedVersion,
                userCursor,
                epochCursor,
                pageLimit + 1);
    }

    private static GroupMemberEpoch mapRow(ResultSet rs, int rowNum) throws SQLException {
        GroupMemberEpoch epoch = new GroupMemberEpoch();
        epoch.setEpochId(COL_EPOCH_ID.read(rs));
        epoch.setGroupId(COL_GROUP_ID.read(rs));
        epoch.setUserId(COL_USER_ID.read(rs));
        epoch.setJoinedVersion(COL_JOINED_VERSION.read(rs));
        epoch.setLeftVersionExclusive(COL_LEFT_VERSION_EXCLUSIVE.read(rs));
        return epoch;
    }
}
