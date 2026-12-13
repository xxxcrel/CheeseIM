package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.GroupRequest;
import com.cheeseocean.im.common.api.enums.HandleResultEnum;
import com.cheeseocean.im.common.core.business.repository.GroupRequestRepository;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImGroupRequestRecord;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Query;
import org.jooq.impl.DSL;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_GROUP_REQUEST;

/**
 * {@link GroupRequestRepository} 的 jOOQ 关系型共享实现。
 *
 * @author xxxcrel
 */
public class JdbcGroupRequestRepository implements GroupRequestRepository {

    private static final Map<String, Field<?>> ALLOWED_FIELDS = Map.of(
            "handleResult", IM_GROUP_REQUEST.HANDLE_RESULT,
            "reqMsg", IM_GROUP_REQUEST.REQ_MSG,
            "handledMsg", IM_GROUP_REQUEST.HANDLED_MSG,
            "handleUserId", IM_GROUP_REQUEST.HANDLE_USER_ID,
            "handledTime", IM_GROUP_REQUEST.HANDLED_TIME,
            "joinSource", IM_GROUP_REQUEST.JOIN_SOURCE,
            "inviterUserId", IM_GROUP_REQUEST.INVITER_USER_ID,
            "ex", IM_GROUP_REQUEST.EX,
            "reqTime", IM_GROUP_REQUEST.REQ_TIME
    );

    private final DSLContext dsl;
    private final Query upsertTemplate;

    public JdbcGroupRequestRepository(DSLContext dsl) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.upsertTemplate = JooqCrudSupport.buildUpsertTemplate(
                dsl, IM_GROUP_REQUEST, IM_GROUP_REQUEST.REQ_TIME);
    }

    @Override
    public Optional<GroupRequest> findByUserAndGroup(String userId, String groupId) {
        if (JdbcSqlSupport.isBlank(userId) || JdbcSqlSupport.isBlank(groupId)) {
            return Optional.empty();
        }
        ImGroupRequestRecord rec = dsl.selectFrom(IM_GROUP_REQUEST)
                .where(IM_GROUP_REQUEST.USER_ID.eq(userId))
                .and(IM_GROUP_REQUEST.GROUP_ID.eq(groupId))
                .fetchOne();
        return rec == null ? Optional.empty() : Optional.of(toDomain(rec));
    }

    @Override
    public List<GroupRequest> findByGroup(String groupId, List<String> userIds) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return List.of();
        }
        List<String> validUsers = JdbcSqlSupport.distinctNonBlank(userIds);
        if (validUsers.isEmpty()) {
            return dsl.selectFrom(IM_GROUP_REQUEST)
                    .where(IM_GROUP_REQUEST.GROUP_ID.eq(groupId))
                    .fetch(JdbcGroupRequestRepository::toDomain);
        }
        List<GroupRequest> results = new ArrayList<>(validUsers.size());
        for (List<String> chunk : JdbcSqlSupport.chunked(validUsers)) {
            results.addAll(dsl.selectFrom(IM_GROUP_REQUEST)
                    .where(IM_GROUP_REQUEST.GROUP_ID.eq(groupId))
                    .and(IM_GROUP_REQUEST.USER_ID.in(chunk))
                    .fetch(JdbcGroupRequestRepository::toDomain));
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
        JooqCrudSupport.upsertBatch(
                dsl, upsertTemplate, valid.stream().map(JdbcGroupRequestRepository::toRecord).toList());
    }

    @Override
    public void delete(String userId, String groupId) {
        if (JdbcSqlSupport.isBlank(userId) || JdbcSqlSupport.isBlank(groupId)) {
            return;
        }
        dsl.deleteFrom(IM_GROUP_REQUEST)
                .where(IM_GROUP_REQUEST.USER_ID.eq(userId))
                .and(IM_GROUP_REQUEST.GROUP_ID.eq(groupId))
                .execute();
    }

    @Override
    public void updateFields(String userId, String groupId, Map<String, Object> fields) {
        if (JdbcSqlSupport.isBlank(userId) || JdbcSqlSupport.isBlank(groupId)
                || fields == null || fields.isEmpty()) {
            return;
        }
        Map<Field<?>, Object> updates = JdbcSqlSupport.buildJooqUpdateMap(fields, ALLOWED_FIELDS);
        if (updates.isEmpty()) {
            return;
        }
        dsl.update(IM_GROUP_REQUEST)
                .set(updates)
                .where(IM_GROUP_REQUEST.USER_ID.eq(userId))
                .and(IM_GROUP_REQUEST.GROUP_ID.eq(groupId))
                .execute();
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
        Condition resultCond = (handleResults == null || handleResults.isEmpty())
                ? DSL.noCondition()
                : IM_GROUP_REQUEST.HANDLE_RESULT.in(handleResults);
        if (validGroups.size() <= JdbcSqlSupport.IN_CLAUSE_CHUNK_SIZE) {
            Condition groupCond = validGroups.isEmpty()
                    ? DSL.noCondition()
                    : IM_GROUP_REQUEST.GROUP_ID.in(validGroups);
            return dsl.selectFrom(IM_GROUP_REQUEST)
                    .where(IM_GROUP_REQUEST.USER_ID.eq(userId))
                    .and(groupCond)
                    .and(resultCond)
                    .orderBy(IM_GROUP_REQUEST.REQ_TIME.desc())
                    .limit(pageSize)
                    .offset(safeOffset)
                    .fetch(JdbcGroupRequestRepository::toDomain);
        }
        List<GroupRequest> loaded = new ArrayList<>();
        for (List<String> chunk : JdbcSqlSupport.chunked(validGroups)) {
            loaded.addAll(dsl.selectFrom(IM_GROUP_REQUEST)
                    .where(IM_GROUP_REQUEST.USER_ID.eq(userId))
                    .and(IM_GROUP_REQUEST.GROUP_ID.in(chunk))
                    .and(resultCond)
                    .fetch(JdbcGroupRequestRepository::toDomain));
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
        Condition resultCond = (handleResults == null || handleResults.isEmpty())
                ? DSL.noCondition()
                : IM_GROUP_REQUEST.HANDLE_RESULT.in(handleResults);
        if (validGroups.size() <= JdbcSqlSupport.IN_CLAUSE_CHUNK_SIZE) {
            return dsl.selectFrom(IM_GROUP_REQUEST)
                    .where(IM_GROUP_REQUEST.GROUP_ID.in(validGroups))
                    .and(resultCond)
                    .orderBy(IM_GROUP_REQUEST.REQ_TIME.desc())
                    .limit(pageSize)
                    .offset(safeOffset)
                    .fetch(JdbcGroupRequestRepository::toDomain);
        }
        List<GroupRequest> loaded = new ArrayList<>();
        for (List<String> chunk : JdbcSqlSupport.chunked(validGroups)) {
            loaded.addAll(dsl.selectFrom(IM_GROUP_REQUEST)
                    .where(IM_GROUP_REQUEST.GROUP_ID.in(chunk))
                    .and(resultCond)
                    .fetch(JdbcGroupRequestRepository::toDomain));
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
        Condition afterCond = afterTs > 0L ? IM_GROUP_REQUEST.REQ_TIME.gt(afterTs) : DSL.noCondition();
        long total = 0L;
        for (List<String> chunk : JdbcSqlSupport.chunked(validGroups)) {
            Long count = dsl.selectCount()
                    .from(IM_GROUP_REQUEST)
                    .where(IM_GROUP_REQUEST.GROUP_ID.in(chunk))
                    .and(IM_GROUP_REQUEST.HANDLE_RESULT.eq(HandleResultEnum.PENDING.getCode()))
                    .and(afterCond)
                    .fetchOne(0, Long.class);
            if (count != null) {
                total += count;
            }
        }
        return total;
    }

    private static ImGroupRequestRecord toRecord(GroupRequest request) {
        ImGroupRequestRecord rec = new ImGroupRequestRecord();
        rec.setUserId(request.getUserId());
        rec.setGroupId(request.getGroupId());
        rec.setHandleResult(request.getHandleResult() != null
                ? request.getHandleResult().getCode()
                : HandleResultEnum.PENDING.getCode());
        rec.setReqMsg(request.getReqMsg());
        rec.setHandledMsg(request.getHandledMsg());
        rec.setHandleUserId(request.getHandleUserId());
        rec.setHandledTime(request.getHandledTime());
        rec.setJoinSource(request.getJoinSource());
        rec.setInviterUserId(request.getInviterUserId());
        rec.setEx(request.getEx());
        rec.setReqTime(request.getReqTime());
        return rec;
    }

    private static GroupRequest toDomain(ImGroupRequestRecord rec) {
        GroupRequest request = new GroupRequest();
        request.setId(rec.getUserId() + ":" + rec.getGroupId());
        request.setUserId(rec.getUserId());
        request.setGroupId(rec.getGroupId());
        request.setHandleResult(HandleResultEnum.fromCode(JooqSupport.intOrZero(rec.getHandleResult())));
        request.setReqMsg(rec.getReqMsg());
        request.setHandledMsg(rec.getHandledMsg());
        request.setHandleUserId(rec.getHandleUserId());
        request.setHandledTime(JooqSupport.longOrZero(rec.getHandledTime()));
        request.setJoinSource(JooqSupport.intOrZero(rec.getJoinSource()));
        request.setInviterUserId(rec.getInviterUserId());
        request.setEx(rec.getEx());
        request.setReqTime(JooqSupport.longOrZero(rec.getReqTime()));
        return request;
    }

    private static int pageSize(int limit) {
        return Math.max(1, limit <= 0 ? 50 : limit);
    }
}
