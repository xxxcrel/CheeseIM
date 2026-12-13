package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.FriendRequest;
import com.cheeseocean.im.common.api.enums.HandleResultEnum;
import com.cheeseocean.im.common.core.business.repository.FriendRequestRepository;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImFriendRequestRecord;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Query;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_FRIEND_REQUEST;

/**
 * {@link FriendRequestRepository} 的 jOOQ 关系型共享实现。
 *
 * @author xxxcrel
 */
public class JdbcFriendRequestRepository implements FriendRequestRepository {

    private static final Map<String, Field<?>> ALLOWED_FIELDS = Map.of(
            "handleResult", IM_FRIEND_REQUEST.HANDLE_RESULT,
            "reqMsg", IM_FRIEND_REQUEST.REQ_MSG,
            "handlerUserId", IM_FRIEND_REQUEST.HANDLER_USER_ID,
            "handleMsg", IM_FRIEND_REQUEST.HANDLE_MSG,
            "handleTime", IM_FRIEND_REQUEST.HANDLE_TIME,
            "ex", IM_FRIEND_REQUEST.EX,
            "createTime", IM_FRIEND_REQUEST.CREATE_TIME,
            "updatedAt", IM_FRIEND_REQUEST.UPDATED_AT
    );

    private final DSLContext dsl;
    private final Query upsertTemplate;

    public JdbcFriendRequestRepository(DSLContext dsl) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.upsertTemplate = JooqCrudSupport.buildUpsertTemplate(
                dsl, IM_FRIEND_REQUEST, IM_FRIEND_REQUEST.CREATE_TIME);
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
        JooqCrudSupport.upsertBatch(
                dsl, upsertTemplate, valid.stream().map(JdbcFriendRequestRepository::toRecord).toList());
    }

    @Override
    public void updateFields(String fromUserId, String toUserId, Map<String, Object> fields) {
        if (JdbcSqlSupport.isBlank(fromUserId) || JdbcSqlSupport.isBlank(toUserId)
                || fields == null || fields.isEmpty()) {
            return;
        }
        Map<Field<?>, Object> updates = JdbcSqlSupport.buildJooqUpdateMap(fields, ALLOWED_FIELDS);
        if (updates.isEmpty()) {
            return;
        }
        dsl.update(IM_FRIEND_REQUEST)
                .set(updates)
                .where(IM_FRIEND_REQUEST.FROM_USER_ID.eq(fromUserId))
                .and(IM_FRIEND_REQUEST.TO_USER_ID.eq(toUserId))
                .execute();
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
        dsl.deleteFrom(IM_FRIEND_REQUEST)
                .where(IM_FRIEND_REQUEST.FROM_USER_ID.eq(fromUserId))
                .and(IM_FRIEND_REQUEST.TO_USER_ID.eq(toUserId))
                .execute();
    }

    @Override
    public FriendRequest find(String fromUserId, String toUserId) {
        if (JdbcSqlSupport.isBlank(fromUserId) || JdbcSqlSupport.isBlank(toUserId)) {
            return null;
        }
        ImFriendRequestRecord rec = dsl.selectFrom(IM_FRIEND_REQUEST)
                .where(IM_FRIEND_REQUEST.FROM_USER_ID.eq(fromUserId))
                .and(IM_FRIEND_REQUEST.TO_USER_ID.eq(toUserId))
                .fetchOne();
        return rec == null ? null : toDomain(rec);
    }

    @Override
    public List<FriendRequest> findBothDirections(String userA, String userB) {
        if (JdbcSqlSupport.isBlank(userA) || JdbcSqlSupport.isBlank(userB)) {
            return new ArrayList<>();
        }
        Condition ab = IM_FRIEND_REQUEST.FROM_USER_ID.eq(userA).and(IM_FRIEND_REQUEST.TO_USER_ID.eq(userB));
        Condition ba = IM_FRIEND_REQUEST.FROM_USER_ID.eq(userB).and(IM_FRIEND_REQUEST.TO_USER_ID.eq(userA));
        return new ArrayList<>(dsl.selectFrom(IM_FRIEND_REQUEST)
                .where(ab.or(ba))
                .orderBy(IM_FRIEND_REQUEST.UPDATED_AT.desc())
                .fetch(JdbcFriendRequestRepository::toDomain));
    }

    @Override
    public List<FriendRequest> findIncoming(String toUserId, List<Integer> handleResults, int limit, int offset) {
        return findByDirection(IM_FRIEND_REQUEST.TO_USER_ID, toUserId, handleResults, limit, offset);
    }

    @Override
    public List<FriendRequest> findOutgoing(String fromUserId, List<Integer> handleResults, int limit, int offset) {
        return findByDirection(IM_FRIEND_REQUEST.FROM_USER_ID, fromUserId, handleResults, limit, offset);
    }

    @Override
    public long countUnhandled(String toUserId, long afterTs) {
        if (JdbcSqlSupport.isBlank(toUserId)) {
            return 0L;
        }
        Long count = dsl.selectCount()
                .from(IM_FRIEND_REQUEST)
                .where(IM_FRIEND_REQUEST.TO_USER_ID.eq(toUserId))
                .and(IM_FRIEND_REQUEST.HANDLE_RESULT.eq(HandleResultEnum.PENDING.getCode()))
                .and(IM_FRIEND_REQUEST.UPDATED_AT.gt(afterTs))
                .fetchOne(0, Long.class);
        return count == null ? 0L : count;
    }

    private List<FriendRequest> findByDirection(
            Field<String> directionField,
            String userId,
            List<Integer> handleResults,
            int limit,
            int offset) {
        if (JdbcSqlSupport.isBlank(userId)) {
            return new ArrayList<>();
        }
        Condition filter = directionField.eq(userId);
        if (handleResults != null && !handleResults.isEmpty()) {
            filter = filter.and(IM_FRIEND_REQUEST.HANDLE_RESULT.in(handleResults));
        }
        return new ArrayList<>(dsl.selectFrom(IM_FRIEND_REQUEST)
                .where(filter)
                .orderBy(IM_FRIEND_REQUEST.UPDATED_AT.desc())
                .limit(limit > 0 ? limit : Integer.MAX_VALUE)
                .offset(Math.max(0, offset))
                .fetch(JdbcFriendRequestRepository::toDomain));
    }

    private static ImFriendRequestRecord toRecord(FriendRequest request) {
        ImFriendRequestRecord rec = new ImFriendRequestRecord();
        rec.setFromUserId(request.getFromUserId());
        rec.setToUserId(request.getToUserId());
        rec.setHandleResult(request.getHandleResult() != null ? request.getHandleResult().getCode() : 0);
        rec.setReqMsg(request.getReqMsg());
        rec.setHandlerUserId(request.getHandlerUserId());
        rec.setHandleMsg(request.getHandleMsg());
        rec.setHandleTime(request.getHandleTime());
        rec.setEx(request.getEx());
        rec.setCreateTime(request.getCreateTime());
        rec.setUpdatedAt(request.getUpdatedAt());
        return rec;
    }

    private static FriendRequest toDomain(ImFriendRequestRecord rec) {
        FriendRequest request = new FriendRequest();
        request.setId(rec.getFromUserId() + ":" + rec.getToUserId());
        request.setFromUserId(rec.getFromUserId());
        request.setToUserId(rec.getToUserId());
        request.setHandleResult(HandleResultEnum.fromCode(JooqSupport.intOrZero(rec.getHandleResult())));
        request.setReqMsg(rec.getReqMsg());
        request.setHandlerUserId(rec.getHandlerUserId());
        request.setHandleMsg(rec.getHandleMsg());
        request.setHandleTime(JooqSupport.longOrZero(rec.getHandleTime()));
        request.setEx(rec.getEx());
        request.setCreateTime(JooqSupport.longOrZero(rec.getCreateTime()));
        request.setUpdatedAt(JooqSupport.longOrZero(rec.getUpdatedAt()));
        return request;
    }
}
