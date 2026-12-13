package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.FriendRequest;
import com.cheeseocean.im.common.api.enums.HandleResultEnum;
import com.cheeseocean.im.common.core.business.repository.FriendRequestRepository;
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
 * {@link FriendRequestRepository} 的关系型共享 JDBC 实现。
 *
 * @author xxxcrel
 */
public class JdbcFriendRequestRepository implements FriendRequestRepository {

    private static final Column<FriendRequest, String> COL_FROM_USER_ID =
            Column.string("from_user_id", FriendRequest::getFromUserId);
    private static final Column<FriendRequest, String> COL_TO_USER_ID =
            Column.string("to_user_id", FriendRequest::getToUserId);
    private static final Column<FriendRequest, Integer> COL_HANDLE_RESULT =
            Column.int32("handle_result", r -> r.getHandleResult() != null ? r.getHandleResult().getCode() : 0);
    private static final Column<FriendRequest, String> COL_REQ_MSG =
            Column.string("req_msg", FriendRequest::getReqMsg);
    private static final Column<FriendRequest, String> COL_HANDLER_USER_ID =
            Column.string("handler_user_id", FriendRequest::getHandlerUserId);
    private static final Column<FriendRequest, String> COL_HANDLE_MSG =
            Column.string("handle_msg", FriendRequest::getHandleMsg);
    private static final Column<FriendRequest, Long> COL_HANDLE_TIME =
            Column.int64("handle_time", FriendRequest::getHandleTime);
    private static final Column<FriendRequest, String> COL_EX = Column.string("ex", FriendRequest::getEx);
    private static final Column<FriendRequest, Long> COL_CREATE_TIME =
            Column.int64("create_time", FriendRequest::getCreateTime);
    private static final Column<FriendRequest, Long> COL_UPDATED_AT =
            Column.int64("updated_at", FriendRequest::getUpdatedAt);

    private static final TableSpec<FriendRequest> TABLE = TableSpec.<FriendRequest>builder("im_friend_request")
            .pk(COL_FROM_USER_ID)
            .pk(COL_TO_USER_ID)
            .column(COL_HANDLE_RESULT)
            .column(COL_REQ_MSG)
            .column(COL_HANDLER_USER_ID)
            .column(COL_HANDLE_MSG)
            .column(COL_HANDLE_TIME)
            .column(COL_EX)
            .column(COL_CREATE_TIME)
            .column(COL_UPDATED_AT)
            .rowMapper(JdbcFriendRequestRepository::mapRow)
            .build();

    private static final Map<String, String> ALLOWED_COLUMNS = Map.of(
            "handleResult", COL_HANDLE_RESULT.name(),
            "reqMsg", COL_REQ_MSG.name(),
            "handlerUserId", COL_HANDLER_USER_ID.name(),
            "handleMsg", COL_HANDLE_MSG.name(),
            "handleTime", COL_HANDLE_TIME.name(),
            "ex", COL_EX.name(),
            "createTime", COL_CREATE_TIME.name(),
            "updatedAt", COL_UPDATED_AT.name()
    );

    private final JdbcTemplate jdbcTemplate;
    private final String upsertSql;

    public JdbcFriendRequestRepository(JdbcTemplate jdbcTemplate, SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        Objects.requireNonNull(dialect, "dialect");
        this.upsertSql = dialect.upsert(
                TABLE,
                List.of(COL_HANDLE_RESULT, COL_REQ_MSG, COL_HANDLER_USER_ID,
                        COL_HANDLE_MSG, COL_HANDLE_TIME, COL_EX, COL_UPDATED_AT));
    }

    @Override
    public void saveAll(List<FriendRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            return;
        }
        List<FriendRequest> valid = new ArrayList<>(requests.stream()
                .filter(r -> r != null
                        && !JdbcSqlSupport.isBlank(r.getFromUserId())
                        && !JdbcSqlSupport.isBlank(r.getToUserId()))
                .toList());
        if (valid.isEmpty()) {
            return;
        }
        valid.sort(Comparator.comparing(FriendRequest::getFromUserId)
                .thenComparing(FriendRequest::getToUserId));
        for (List<FriendRequest> chunk : JdbcSqlSupport.chunked(valid, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
            jdbcTemplate.batchUpdate(upsertSql, TABLE.batchSetter(chunk));
        }
    }

    @Override
    public void updateFields(String fromUserId, String toUserId, Map<String, Object> fields) {
        if (JdbcSqlSupport.isBlank(fromUserId) || JdbcSqlSupport.isBlank(toUserId)
                || fields == null || fields.isEmpty()) {
            return;
        }
        JdbcSqlSupport.DynamicSetClause setClause = JdbcSqlSupport.buildDynamicSet(fields, ALLOWED_COLUMNS);
        if (setClause.sql().isEmpty()) {
            return;
        }
        List<Object> params = new ArrayList<>(setClause.params());
        params.add(fromUserId);
        params.add(toUserId);
        jdbcTemplate.update(
                "UPDATE im_friend_request SET " + setClause.sql() + " WHERE from_user_id = ? AND to_user_id = ?",
                params.toArray());
    }

    @Override
    public void update(FriendRequest request) {
        if (request == null || JdbcSqlSupport.isBlank(request.getFromUserId())
                || JdbcSqlSupport.isBlank(request.getToUserId())) {
            return;
        }
        saveAll(List.of(request));
    }

    @Override
    public void delete(String fromUserId, String toUserId) {
        if (JdbcSqlSupport.isBlank(fromUserId) || JdbcSqlSupport.isBlank(toUserId)) {
            return;
        }
        jdbcTemplate.update(TABLE.deleteByPkSql(), fromUserId, toUserId);
    }

    @Override
    public FriendRequest find(String fromUserId, String toUserId) {
        if (JdbcSqlSupport.isBlank(fromUserId) || JdbcSqlSupport.isBlank(toUserId)) {
            return null;
        }
        List<FriendRequest> rows = jdbcTemplate.query(
                TABLE.selectByPkSql(),
                TABLE.rowMapper(),
                fromUserId,
                toUserId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Override
    public List<FriendRequest> findBothDirections(String userA, String userB) {
        if (JdbcSqlSupport.isBlank(userA) || JdbcSqlSupport.isBlank(userB)) {
            return new ArrayList<>();
        }
        String sql = TABLE.selectFromSql()
                + "WHERE (from_user_id = ? AND to_user_id = ?) OR (from_user_id = ? AND to_user_id = ?) "
                + "ORDER BY updated_at DESC";
        return new ArrayList<>(jdbcTemplate.query(sql, TABLE.rowMapper(), userA, userB, userB, userA));
    }

    @Override
    public List<FriendRequest> findIncoming(String toUserId, List<Integer> handleResults, int limit, int offset) {
        return findByDirection("to_user_id", toUserId, handleResults, limit, offset);
    }

    @Override
    public List<FriendRequest> findOutgoing(String fromUserId, List<Integer> handleResults, int limit, int offset) {
        return findByDirection("from_user_id", fromUserId, handleResults, limit, offset);
    }

    @Override
    public long countUnhandled(String toUserId, long afterTs) {
        if (JdbcSqlSupport.isBlank(toUserId)) {
            return 0L;
        }
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM im_friend_request WHERE to_user_id = ? AND handle_result = ? AND updated_at > ?",
                Long.class,
                toUserId,
                HandleResultEnum.PENDING.getCode(),
                afterTs);
        return count == null ? 0L : count;
    }

    private List<FriendRequest> findByDirection(
            String directionColumn,
            String userId,
            List<Integer> handleResults,
            int limit,
            int offset) {
        if (JdbcSqlSupport.isBlank(userId)) {
            return new ArrayList<>();
        }
        StringBuilder sql = new StringBuilder(TABLE.selectFromSql())
                .append("WHERE ").append(directionColumn).append(" = ? ");
        List<Object> params = new ArrayList<>();
        params.add(userId);
        if (handleResults != null && !handleResults.isEmpty()) {
            sql.append("AND handle_result IN (")
                    .append(JdbcSqlSupport.placeholders(handleResults.size()))
                    .append(") ");
            params.addAll(handleResults);
        }
        sql.append("ORDER BY updated_at DESC LIMIT ? OFFSET ?");
        params.add(limit > 0 ? limit : Integer.MAX_VALUE);
        params.add(Math.max(0, offset));
        return new ArrayList<>(jdbcTemplate.query(sql.toString(), TABLE.rowMapper(), params.toArray()));
    }

    private static FriendRequest mapRow(ResultSet rs, int rowNum) throws SQLException {
        String fromUserId = COL_FROM_USER_ID.read(rs);
        String toUserId = COL_TO_USER_ID.read(rs);
        FriendRequest request = new FriendRequest();
        request.setId(fromUserId + ":" + toUserId);
        request.setFromUserId(fromUserId);
        request.setToUserId(toUserId);
        request.setHandleResult(HandleResultEnum.fromCode(COL_HANDLE_RESULT.read(rs)));
        request.setReqMsg(COL_REQ_MSG.read(rs));
        request.setHandlerUserId(COL_HANDLER_USER_ID.read(rs));
        request.setHandleMsg(COL_HANDLE_MSG.read(rs));
        request.setHandleTime(COL_HANDLE_TIME.read(rs));
        request.setEx(COL_EX.read(rs));
        request.setCreateTime(COL_CREATE_TIME.read(rs));
        request.setUpdatedAt(COL_UPDATED_AT.read(rs));
        return request;
    }
}
