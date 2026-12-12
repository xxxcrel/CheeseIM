package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.GroupMemberEpoch;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * {@link GroupMemberEpochRepository} 的关系型共享 JDBC 实现。
 *
 * @author xxxcrel
 */
public class JdbcGroupMemberEpochRepository implements GroupMemberEpochRepository {

    private final JdbcTemplate jdbcTemplate;
    private final SqlDialect dialect;
    private final RowMapper<GroupMemberEpoch> rowMapper;

    public JdbcGroupMemberEpochRepository(JdbcTemplate jdbcTemplate, SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        this.rowMapper = this::mapRow;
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
        List<GroupMemberEpoch> valid = epochs.stream()
                .filter(e -> e != null && !JdbcSqlSupport.isBlank(e.getEpochId()))
                .toList();
        if (valid.isEmpty()) {
            return;
        }
        jdbcTemplate.batchUpdate(dialect.insertGroupMemberEpochIgnoreSql(), new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                GroupMemberEpoch e = valid.get(i);
                ps.setString(1, e.getEpochId());
                ps.setString(2, e.getGroupId());
                ps.setString(3, e.getUserId());
                ps.setLong(4, e.getJoinedVersion());
                ps.setLong(5, e.getLeftVersionExclusive());
            }

            @Override
            public int getBatchSize() {
                return valid.size();
            }
        });
    }

    @Override
    public void closeAll(String groupId, List<String> userIds, long leftVersionExclusive) {
        List<String> validUsers = JdbcSqlSupport.distinctNonBlank(userIds);
        if (JdbcSqlSupport.isBlank(groupId) || validUsers.isEmpty()) {
            return;
        }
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
        String sql = """
                SELECT epoch_id, group_id, user_id, joined_version, left_version_exclusive
                FROM im_group_member_epoch
                WHERE group_id = ?
                  AND joined_version <= ?
                  AND left_version_exclusive > ?
                  AND (
                      joined_version > ?
                      OR (joined_version = ? AND user_id > ?)
                      OR (joined_version = ? AND user_id = ? AND epoch_id > ?)
                  )
                ORDER BY joined_version ASC, user_id ASC, epoch_id ASC
                LIMIT ?
                """;
        return jdbcTemplate.query(
                sql,
                rowMapper,
                groupId,
                snapshotVersion,
                snapshotVersion,
                afterJoinedVersion,
                afterJoinedVersion,
                userCursor,
                afterJoinedVersion,
                userCursor,
                epochCursor,
                pageLimit + 1);
    }

    private GroupMemberEpoch mapRow(ResultSet rs, int rowNum) throws SQLException {
        GroupMemberEpoch epoch = new GroupMemberEpoch();
        epoch.setEpochId(rs.getString("epoch_id"));
        epoch.setGroupId(rs.getString("group_id"));
        epoch.setUserId(rs.getString("user_id"));
        epoch.setJoinedVersion(rs.getLong("joined_version"));
        epoch.setLeftVersionExclusive(rs.getLong("left_version_exclusive"));
        return epoch;
    }
}
