package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.enums.GroupStatusEnum;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.enums.NeedVerificationEnum;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImGroupRecord;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Query;
import org.jooq.impl.DSL;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_GROUP;

/**
 * {@link GroupRepository} 的 jOOQ 关系型共享实现。
 *
 * @author xxxcrel
 */
public class JdbcGroupRepository implements GroupRepository {

    private static final Map<String, Field<?>> ALLOWED_FIELDS = Map.ofEntries(
            Map.entry("groupName", IM_GROUP.GROUP_NAME),
            Map.entry("notification", IM_GROUP.NOTIFICATION),
            Map.entry("introduction", IM_GROUP.INTRODUCTION),
            Map.entry("avatarUrl", IM_GROUP.AVATAR_URL),
            Map.entry("faceUrl", IM_GROUP.AVATAR_URL),
            Map.entry("ex", IM_GROUP.EX),
            Map.entry("status", IM_GROUP.STATUS),
            Map.entry("creatorUserId", IM_GROUP.CREATOR_USER_ID),
            Map.entry("groupType", IM_GROUP.GROUP_TYPE),
            Map.entry("needVerification", IM_GROUP.NEED_VERIFICATION),
            Map.entry("lookMemberInfo", IM_GROUP.LOOK_MEMBER_INFO),
            Map.entry("applyMemberFriend", IM_GROUP.APPLY_MEMBER_FRIEND),
            Map.entry("notificationUpdateTime", IM_GROUP.NOTIFICATION_UPDATE_TIME),
            Map.entry("notificationUserId", IM_GROUP.NOTIFICATION_USER_ID),
            Map.entry("membershipVersion", IM_GROUP.MEMBERSHIP_VERSION),
            Map.entry("createTime", IM_GROUP.CREATE_TIME)
    );

    private final DSLContext dsl;
    private final TransactionTemplate transactionTemplate;
    private final Query upsertTemplate;

    public JdbcGroupRepository(DSLContext dsl, TransactionTemplate transactionTemplate) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
        this.upsertTemplate = JooqCrudSupport.buildUpsertTemplate(
                dsl, IM_GROUP, IM_GROUP.CREATE_TIME, IM_GROUP.MEMBERSHIP_VERSION);
    }

    @Override
    public Optional<Group> findById(String groupId) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return Optional.empty();
        }
        ImGroupRecord rec = dsl.selectFrom(IM_GROUP)
                .where(IM_GROUP.GROUP_ID.eq(groupId))
                .fetchOne();
        return rec == null ? Optional.empty() : Optional.of(toDomain(rec));
    }

    @Override
    public List<Group> findByIds(List<String> groupIds) {
        List<String> validIds = JdbcSqlSupport.distinctNonBlank(groupIds);
        if (validIds.isEmpty()) {
            return new ArrayList<>();
        }
        List<Group> results = new ArrayList<>(validIds.size());
        for (List<String> chunk : JdbcSqlSupport.chunked(validIds)) {
            results.addAll(dsl.selectFrom(IM_GROUP)
                    .where(IM_GROUP.GROUP_ID.in(chunk))
                    .fetch(JdbcGroupRepository::toDomain));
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
        JooqCrudSupport.upsertBatch(dsl, upsertTemplate, valid.stream().map(JdbcGroupRepository::toRecord).toList());
    }

    @Override
    public void updateFields(String groupId, Map<String, Object> fields) {
        if (JdbcSqlSupport.isBlank(groupId) || fields == null || fields.isEmpty()) {
            return;
        }
        Map<Field<?>, Object> updates = JdbcSqlSupport.buildJooqUpdateMap(fields, ALLOWED_FIELDS);
        if (updates.isEmpty()) {
            return;
        }
        dsl.update(IM_GROUP)
                .set(updates)
                .where(IM_GROUP.GROUP_ID.eq(groupId))
                .execute();
    }

    @Override
    public boolean exists(String groupId) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return false;
        }
        return dsl.fetchExists(dsl.selectOne().from(IM_GROUP).where(IM_GROUP.GROUP_ID.eq(groupId)));
    }

    @Override
    public void updateStatus(String groupId, int status) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return;
        }
        dsl.update(IM_GROUP)
                .set(IM_GROUP.STATUS, status)
                .where(IM_GROUP.GROUP_ID.eq(groupId))
                .execute();
    }

    @Override
    public boolean initializeMembershipVersion(String groupId) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return false;
        }
        return dsl.update(IM_GROUP)
                .set(IM_GROUP.MEMBERSHIP_VERSION, 1L)
                .where(IM_GROUP.GROUP_ID.eq(groupId))
                .and(IM_GROUP.MEMBERSHIP_VERSION.eq(0L))
                .execute() == 1;
    }

    @Override
    public long incrementMembershipVersion(String groupId) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return 0L;
        }
        return JdbcSqlSupport.executeWithDeadlockRetry(() -> {
            Long version = transactionTemplate.execute(status -> {
                int updated = dsl.update(IM_GROUP)
                        .set(IM_GROUP.MEMBERSHIP_VERSION, IM_GROUP.MEMBERSHIP_VERSION.plus(1L))
                        .where(IM_GROUP.GROUP_ID.eq(groupId))
                        .and(IM_GROUP.MEMBERSHIP_VERSION.gt(0L))
                        .execute();
                if (updated == 0) {
                    return 0L;
                }
                Long current = dsl.select(IM_GROUP.MEMBERSHIP_VERSION)
                        .from(IM_GROUP)
                        .where(IM_GROUP.GROUP_ID.eq(groupId))
                        .fetchOne(IM_GROUP.MEMBERSHIP_VERSION);
                return current == null ? 0L : current;
            });
            return version == null ? 0L : version;
        });
    }

    @Override
    public List<Group> pageByKeyword(String keyword, int limit, int offset) {
        int pageSize = pageSize(limit);
        int safeOffset = Math.max(0, offset);
        Condition filter = IM_GROUP.STATUS.ne(GroupStatusEnum.DISBANDED.getCode());
        if (!JdbcSqlSupport.isBlank(keyword)) {
            filter = filter.and(JooqSupport.lowerContains(IM_GROUP.GROUP_NAME, keyword));
        }
        return dsl.selectFrom(IM_GROUP)
                .where(filter)
                .orderBy(IM_GROUP.CREATE_TIME.desc())
                .limit(pageSize)
                .offset(safeOffset)
                .fetch(JdbcGroupRepository::toDomain);
    }

    @Override
    public long countByKeyword(String keyword) {
        Condition filter = IM_GROUP.STATUS.ne(GroupStatusEnum.DISBANDED.getCode());
        if (!JdbcSqlSupport.isBlank(keyword)) {
            filter = filter.and(JooqSupport.lowerContains(IM_GROUP.GROUP_NAME, keyword));
        }
        Long count = dsl.selectCount()
                .from(IM_GROUP)
                .where(filter)
                .fetchOne(0, Long.class);
        return count == null ? 0L : count;
    }

    @Override
    public List<String> findJoinSortedGroupIds(List<String> groupIds) {
        List<String> validIds = JdbcSqlSupport.distinctNonBlank(groupIds);
        if (validIds.isEmpty()) {
            return new ArrayList<>();
        }
        if (validIds.size() <= JdbcSqlSupport.IN_CLAUSE_CHUNK_SIZE) {
            return dsl.select(IM_GROUP.GROUP_ID)
                    .from(IM_GROUP)
                    .where(IM_GROUP.STATUS.ne(GroupStatusEnum.DISBANDED.getCode()))
                    .and(IM_GROUP.GROUP_ID.in(validIds))
                    .orderBy(IM_GROUP.GROUP_NAME.asc(), IM_GROUP.CREATE_TIME.asc())
                    .fetch(IM_GROUP.GROUP_ID);
        }
        List<Group> loaded = new ArrayList<>(validIds.size());
        for (List<String> chunk : JdbcSqlSupport.chunked(validIds)) {
            loaded.addAll(dsl.selectFrom(IM_GROUP)
                    .where(IM_GROUP.STATUS.ne(GroupStatusEnum.DISBANDED.getCode()))
                    .and(IM_GROUP.GROUP_ID.in(chunk))
                    .fetch(JdbcGroupRepository::toDomain));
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
        Condition keywordCond = JdbcSqlSupport.isBlank(keyword)
                ? DSL.noCondition()
                : JooqSupport.lowerContains(IM_GROUP.GROUP_NAME, keyword);
        if (validIds.size() <= JdbcSqlSupport.IN_CLAUSE_CHUNK_SIZE) {
            return dsl.selectFrom(IM_GROUP)
                    .where(IM_GROUP.STATUS.ne(GroupStatusEnum.DISBANDED.getCode()))
                    .and(IM_GROUP.GROUP_ID.in(validIds))
                    .and(keywordCond)
                    .orderBy(IM_GROUP.GROUP_NAME.asc(), IM_GROUP.CREATE_TIME.asc())
                    .limit(pageSize)
                    .offset(safeOffset)
                    .fetch(JdbcGroupRepository::toDomain);
        }
        List<Group> loaded = new ArrayList<>();
        for (List<String> chunk : JdbcSqlSupport.chunked(validIds)) {
            loaded.addAll(dsl.selectFrom(IM_GROUP)
                    .where(IM_GROUP.STATUS.ne(GroupStatusEnum.DISBANDED.getCode()))
                    .and(IM_GROUP.GROUP_ID.in(chunk))
                    .and(keywordCond)
                    .fetch(JdbcGroupRepository::toDomain));
        }
        loaded.sort(Comparator.comparing(Group::getGroupName, Comparator.nullsFirst(String::compareTo))
                .thenComparingLong(Group::getCreateTime));
        if (safeOffset >= loaded.size()) {
            return new ArrayList<>();
        }
        return new ArrayList<>(loaded.subList(safeOffset, Math.min(loaded.size(), safeOffset + pageSize)));
    }

    private static ImGroupRecord toRecord(Group group) {
        ImGroupRecord rec = new ImGroupRecord();
        rec.setGroupId(group.getGroupId());
        rec.setGroupName(group.getGroupName());
        rec.setNotification(group.getNotification());
        rec.setIntroduction(group.getIntroduction());
        rec.setAvatarUrl(group.getAvatarUrl());
        rec.setEx(group.getEx());
        rec.setStatus(group.getStatus() != null ? group.getStatus().getCode() : GroupStatusEnum.NORMAL.getCode());
        rec.setCreatorUserId(group.getCreatorUserId());
        rec.setGroupType(group.getGroupType() != null
                ? group.getGroupType().getCode()
                : GroupTypeEnum.NORMAL_GROUP.getCode());
        rec.setNeedVerification(group.getNeedVerification() != null ? group.getNeedVerification().getCode() : 0);
        rec.setLookMemberInfo(group.getLookMemberInfo());
        rec.setApplyMemberFriend(group.getApplyMemberFriend());
        rec.setNotificationUpdateTime(group.getNotificationUpdateTime());
        rec.setNotificationUserId(group.getNotificationUserId());
        rec.setMembershipVersion(group.getMembershipVersion());
        rec.setCreateTime(group.getCreateTime());
        return rec;
    }

    private static Group toDomain(ImGroupRecord rec) {
        Group group = new Group();
        group.setGroupId(rec.getGroupId());
        group.setGroupName(rec.getGroupName());
        group.setNotification(rec.getNotification());
        group.setIntroduction(rec.getIntroduction());
        group.setAvatarUrl(rec.getAvatarUrl());
        group.setEx(rec.getEx());
        group.setStatus(GroupStatusEnum.fromCode(JooqSupport.intOrZero(rec.getStatus())));
        group.setCreatorUserId(rec.getCreatorUserId());
        group.setGroupType(GroupTypeEnum.fromCode(JooqSupport.intOrZero(rec.getGroupType())));
        group.setNeedVerification(NeedVerificationEnum.fromCode(JooqSupport.intOrZero(rec.getNeedVerification())));
        group.setLookMemberInfo(JooqSupport.intOrZero(rec.getLookMemberInfo()));
        group.setApplyMemberFriend(JooqSupport.intOrZero(rec.getApplyMemberFriend()));
        group.setNotificationUpdateTime(JooqSupport.longOrZero(rec.getNotificationUpdateTime()));
        group.setNotificationUserId(rec.getNotificationUserId());
        group.setMembershipVersion(JooqSupport.longOrZero(rec.getMembershipVersion()));
        group.setCreateTime(JooqSupport.longOrZero(rec.getCreateTime()));
        return group;
    }

    private static int pageSize(int limit) {
        return Math.max(1, limit <= 0 ? 50 : limit);
    }
}
