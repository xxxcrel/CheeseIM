package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.GroupRequest;
import com.cheeseocean.im.common.api.enums.HandleResultEnum;
import com.cheeseocean.im.common.core.business.repository.GroupRequestRepository;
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
 * {@link GroupRequestRepository} 的关系型共享 JDBC 实现。
 *
 * @author xxxcrel
 */
public class JdbcGroupRequestRepository implements GroupRequestRepository {

    private static final Column<GroupRequest, String> COL_USER_ID = Column.string("user_id", GroupRequest::getUserId);
    private static final Column<GroupRequest, String> COL_GROUP_ID =
            Column.string("group_id", GroupRequest::getGroupId);
    private static final Column<GroupRequest, Integer> COL_HANDLE_RESULT = Column.int32(
            "handle_result",
            r -> r.getHandleResult() != null ? r.getHandleResult().getCode() : HandleResultEnum.PENDING.getCode());
    private static final Column<GroupRequest, String> COL_REQ_MSG = Column.string("req_msg", GroupRequest::getReqMsg);
    private static final Column<GroupRequest, String> COL_HANDLED_MSG =
            Column.string("handled_msg", GroupRequest::getHandledMsg);
    private static final Column<GroupRequest, String> COL_HANDLE_USER_ID =
            Column.string("handle_user_id", GroupRequest::getHandleUserId);
    private static final Column<GroupRequest, Long> COL_HANDLED_TIME =
            Column.int64("handled_time", GroupRequest::getHandledTime);
    private static final Column<GroupRequest, Integer> COL_JOIN_SOURCE =
            Column.int32("join_source", GroupRequest::getJoinSource);
    private static final Column<GroupRequest, String> COL_INVITER_USER_ID =
            Column.string("inviter_user_id", GroupRequest::getInviterUserId);
    private static final Column<GroupRequest, String> COL_EX = Column.string("ex", GroupRequest::getEx);
    private static final Column<GroupRequest, Long> COL_REQ_TIME = Column.int64("req_time", GroupRequest::getReqTime);

    private static final TableSpec<GroupRequest> TABLE = TableSpec.<GroupRequest>builder("im_group_request")
            .pk(COL_USER_ID)
            .pk(COL_GROUP_ID)
            .column(COL_HANDLE_RESULT)
            .column(COL_REQ_MSG)
            .column(COL_HANDLED_MSG)
            .column(COL_HANDLE_USER_ID)
            .column(COL_HANDLED_TIME)
            .column(COL_JOIN_SOURCE)
            .column(COL_INVITER_USER_ID)
            .column(COL_EX)
            .column(COL_REQ_TIME)
            .rowMapper(JdbcGroupRequestRepository::mapRow)
            .build();

    private static final Map<String, String> ALLOWED_COLUMNS = Map.of(
            "handleResult", COL_HANDLE_RESULT.name(),
            "reqMsg", COL_REQ_MSG.name(),
            "handledMsg", COL_HANDLED_MSG.name(),
            "handleUserId", COL_HANDLE_USER_ID.name(),
            "handledTime", COL_HANDLED_TIME.name(),
            "joinSource", COL_JOIN_SOURCE.name(),
            "inviterUserId", COL_INVITER_USER_ID.name(),
            "ex", COL_EX.name(),
            "reqTime", COL_REQ_TIME.name()
    );

    private final JdbcTemplate jdbcTemplate;
    private final String upsertSql;

    public JdbcGroupRequestRepository(JdbcTemplate jdbcTemplate, SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        Objects.requireNonNull(dialect, "dialect");
        this.upsertSql = dialect.upsert(
                TABLE,
                List.of(COL_HANDLE_RESULT, COL_REQ_MSG, COL_HANDLED_MSG, COL_HANDLE_USER_ID,
                        COL_HANDLED_TIME, COL_JOIN_SOURCE, COL_INVITER_USER_ID, COL_EX));
    }

    @Override
    public Optional<GroupRequest> findByUserAndGroup(String userId, String groupId) {
        if (JdbcSqlSupport.isBlank(userId) || JdbcSqlSupport.isBlank(groupId)) {
            return Optional.empty();
        }
        List<GroupRequest> rows = jdbcTemplate.query(
                TABLE.selectByPkSql(),
                TABLE.rowMapper(),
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
            return jdbcTemplate.query(TABLE.selectFromSql() + "WHERE group_id = ?", TABLE.rowMapper(), groupId);
        }
        List<GroupRequest> results = new ArrayList<>(validUsers.size());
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
    public void saveAll(List<GroupRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            return;
        }
        List<GroupRequest> valid = new ArrayList<>(requests.stream()
                .filter(r -> r != null
                        && !JdbcSqlSupport.isBlank(r.getUserId())
                        && !JdbcSqlSupport.isBlank(r.getGroupId()))
                .toList());
        if (valid.isEmpty()) {
            return;
        }
        valid.sort(Comparator.comparing(GroupRequest::getUserId).thenComparing(GroupRequest::getGroupId));
        for (List<GroupRequest> chunk : JdbcSqlSupport.chunked(valid, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
            jdbcTemplate.batchUpdate(upsertSql, TABLE.batchSetter(chunk));
        }
    }

    @Override
    public void delete(String userId, String groupId) {
        if (JdbcSqlSupport.isBlank(userId) || JdbcSqlSupport.isBlank(groupId)) {
            return;
        }
        jdbcTemplate.update(TABLE.deleteByPkSql(), userId, groupId);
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
        int pageSize = pageSize(limit);
        int safeOffset = Math.max(0, offset);
        List<String> validGroups = JdbcSqlSupport.distinctNonBlank(groupIds);
        if (validGroups.size() <= JdbcSqlSupport.IN_CLAUSE_CHUNK_SIZE) {
            StringBuilder sql = new StringBuilder(TABLE.selectFromSql()).append("WHERE user_id = ? ");
            List<Object> params = new ArrayList<>();
            params.add(userId);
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
            params.add(pageSize);
            params.add(safeOffset);
            return jdbcTemplate.query(sql.toString(), TABLE.rowMapper(), params.toArray());
        }
        List<GroupRequest> loaded = new ArrayList<>();
        for (List<String> chunk : JdbcSqlSupport.chunked(validGroups)) {
            StringBuilder sql = new StringBuilder(TABLE.selectFromSql())
                    .append("WHERE user_id = ? AND group_id IN (")
                    .append(JdbcSqlSupport.placeholders(chunk.size()))
                    .append(") ");
            List<Object> params = new ArrayList<>();
            params.add(userId);
            params.addAll(chunk);
            if (handleResults != null && !handleResults.isEmpty()) {
                sql.append("AND handle_result IN (")
                        .append(JdbcSqlSupport.placeholders(handleResults.size()))
                        .append(") ");
                params.addAll(handleResults);
            }
            loaded.addAll(jdbcTemplate.query(sql.toString(), TABLE.rowMapper(), params.toArray()));
        }
        loaded.sort(Comparator.comparingLong(GroupRequest::getReqTime).reversed());
        if (safeOffset >= loaded.size()) {
            return new ArrayList<>();
        }
        return new ArrayList<>(loaded.subList(safeOffset, Math.min(loaded.size(), safeOffset + pageSize)));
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
        int pageSize = pageSize(limit);
        int safeOffset = Math.max(0, offset);
        if (validGroups.size() <= JdbcSqlSupport.IN_CLAUSE_CHUNK_SIZE) {
            StringBuilder sql = new StringBuilder(TABLE.selectFromSql())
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
            params.add(pageSize);
            params.add(safeOffset);
            return jdbcTemplate.query(sql.toString(), TABLE.rowMapper(), params.toArray());
        }
        List<GroupRequest> loaded = new ArrayList<>();
        for (List<String> chunk : JdbcSqlSupport.chunked(validGroups)) {
            StringBuilder sql = new StringBuilder(TABLE.selectFromSql())
                    .append("WHERE group_id IN (")
                    .append(JdbcSqlSupport.placeholders(chunk.size()))
                    .append(") ");
            List<Object> params = new ArrayList<>(chunk);
            if (handleResults != null && !handleResults.isEmpty()) {
                sql.append("AND handle_result IN (")
                        .append(JdbcSqlSupport.placeholders(handleResults.size()))
                        .append(") ");
                params.addAll(handleResults);
            }
            loaded.addAll(jdbcTemplate.query(sql.toString(), TABLE.rowMapper(), params.toArray()));
        }
        loaded.sort(Comparator.comparingLong(GroupRequest::getReqTime).reversed());
        if (safeOffset >= loaded.size()) {
            return new ArrayList<>();
        }
        return new ArrayList<>(loaded.subList(safeOffset, Math.min(loaded.size(), safeOffset + pageSize)));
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

    private static GroupRequest mapRow(ResultSet rs, int rowNum) throws SQLException {
        String userId = COL_USER_ID.read(rs);
        String groupId = COL_GROUP_ID.read(rs);
        GroupRequest request = new GroupRequest();
        request.setId(userId + ":" + groupId);
        request.setUserId(userId);
        request.setGroupId(groupId);
        request.setHandleResult(HandleResultEnum.fromCode(COL_HANDLE_RESULT.read(rs)));
        request.setReqMsg(COL_REQ_MSG.read(rs));
        request.setHandledMsg(COL_HANDLED_MSG.read(rs));
        request.setHandleUserId(COL_HANDLE_USER_ID.read(rs));
        request.setHandledTime(COL_HANDLED_TIME.read(rs));
        request.setJoinSource(COL_JOIN_SOURCE.read(rs));
        request.setInviterUserId(COL_INVITER_USER_ID.read(rs));
        request.setEx(COL_EX.read(rs));
        request.setReqTime(COL_REQ_TIME.read(rs));
        return request;
    }

    private static int pageSize(int limit) {
        return Math.max(1, limit <= 0 ? 50 : limit);
    }
}
