package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.GroupMember;
import com.cheeseocean.im.common.api.enums.GroupMemberRoleEnum;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImGroupMemberRecord;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Query;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_GROUP_MEMBER;

/**
 * {@link GroupMemberRepository} 的 jOOQ 关系型共享实现。
 *
 * @author xxxcrel
 */
public class JdbcGroupMemberRepository implements GroupMemberRepository {

    private static final Map<String, Field<?>> ALLOWED_FIELDS = Map.ofEntries(
            Map.entry("nickname", IM_GROUP_MEMBER.NICKNAME),
            Map.entry("avatarUrl", IM_GROUP_MEMBER.AVATAR_URL),
            Map.entry("faceUrl", IM_GROUP_MEMBER.AVATAR_URL),
            Map.entry("roleLevel", IM_GROUP_MEMBER.ROLE_LEVEL),
            Map.entry("joinSource", IM_GROUP_MEMBER.JOIN_SOURCE),
            Map.entry("inviterUserId", IM_GROUP_MEMBER.INVITER_USER_ID),
            Map.entry("operatorUserId", IM_GROUP_MEMBER.OPERATOR_USER_ID),
            Map.entry("muteEndTime", IM_GROUP_MEMBER.MUTE_END_TIME),
            Map.entry("ex", IM_GROUP_MEMBER.EX),
            Map.entry("joinTime", IM_GROUP_MEMBER.JOIN_TIME)
    );

    private final DSLContext dsl;
    private final Query upsertTemplate;

    public JdbcGroupMemberRepository(DSLContext dsl) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.upsertTemplate = JooqCrudSupport.buildUpsertTemplate(dsl, IM_GROUP_MEMBER, IM_GROUP_MEMBER.JOIN_TIME);
    }

    @Override
    public Optional<GroupMember> findByGroupAndUser(String groupId, String userId) {
        if (JdbcSqlSupport.isBlank(groupId) || JdbcSqlSupport.isBlank(userId)) {
            return Optional.empty();
        }
        ImGroupMemberRecord rec = dsl.selectFrom(IM_GROUP_MEMBER)
                .where(IM_GROUP_MEMBER.GROUP_ID.eq(groupId))
                .and(IM_GROUP_MEMBER.USER_ID.eq(userId))
                .fetchOne();
        return rec == null ? Optional.empty() : Optional.of(toDomain(rec));
    }

    @Override
    public Optional<GroupMember> findOwner(String groupId) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return Optional.empty();
        }
        ImGroupMemberRecord rec = dsl.selectFrom(IM_GROUP_MEMBER)
                .where(IM_GROUP_MEMBER.GROUP_ID.eq(groupId))
                .and(IM_GROUP_MEMBER.ROLE_LEVEL.eq(GroupMemberRoleEnum.OWNER.getCode()))
                .limit(1)
                .fetchOne();
        return rec == null ? Optional.empty() : Optional.of(toDomain(rec));
    }

    @Override
    public List<GroupMember> findByGroupId(String groupId) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return List.of();
        }
        return dsl.selectFrom(IM_GROUP_MEMBER)
                .where(IM_GROUP_MEMBER.GROUP_ID.eq(groupId))
                .orderBy(IM_GROUP_MEMBER.ROLE_LEVEL.desc(), IM_GROUP_MEMBER.JOIN_TIME.asc())
                .fetch(JdbcGroupMemberRepository::toDomain);
    }

    @Override
    public List<GroupMember> find(String groupId, List<String> userIds) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return new ArrayList<>();
        }
        List<String> validUsers = JdbcSqlSupport.distinctNonBlank(userIds);
        if (validUsers.isEmpty()) {
            return new ArrayList<>(dsl.selectFrom(IM_GROUP_MEMBER)
                    .where(IM_GROUP_MEMBER.GROUP_ID.eq(groupId))
                    .fetch(JdbcGroupMemberRepository::toDomain));
        }
        List<GroupMember> results = new ArrayList<>(validUsers.size());
        for (List<String> chunk : JdbcSqlSupport.chunked(validUsers)) {
            results.addAll(dsl.selectFrom(IM_GROUP_MEMBER)
                    .where(IM_GROUP_MEMBER.GROUP_ID.eq(groupId))
                    .and(IM_GROUP_MEMBER.USER_ID.in(chunk))
                    .fetch(JdbcGroupMemberRepository::toDomain));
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
            return new ArrayList<>(dsl.selectFrom(IM_GROUP_MEMBER)
                    .where(IM_GROUP_MEMBER.USER_ID.eq(userId))
                    .fetch(JdbcGroupMemberRepository::toDomain));
        }
        List<GroupMember> results = new ArrayList<>(validGroups.size());
        for (List<String> chunk : JdbcSqlSupport.chunked(validGroups)) {
            results.addAll(dsl.selectFrom(IM_GROUP_MEMBER)
                    .where(IM_GROUP_MEMBER.USER_ID.eq(userId))
                    .and(IM_GROUP_MEMBER.GROUP_ID.in(chunk))
                    .fetch(JdbcGroupMemberRepository::toDomain));
        }
        return results;
    }

    @Override
    public List<String> findGroupIdsByUserId(String userId) {
        if (JdbcSqlSupport.isBlank(userId)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(dsl.select(IM_GROUP_MEMBER.GROUP_ID)
                .from(IM_GROUP_MEMBER)
                .where(IM_GROUP_MEMBER.USER_ID.eq(userId))
                .orderBy(IM_GROUP_MEMBER.ROLE_LEVEL.desc(), IM_GROUP_MEMBER.JOIN_TIME.asc())
                .fetch(IM_GROUP_MEMBER.GROUP_ID));
    }

    @Override
    public List<String> findManagedGroupIds(String userId) {
        if (JdbcSqlSupport.isBlank(userId)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(dsl.select(IM_GROUP_MEMBER.GROUP_ID)
                .from(IM_GROUP_MEMBER)
                .where(IM_GROUP_MEMBER.USER_ID.eq(userId))
                .and(IM_GROUP_MEMBER.ROLE_LEVEL.in(
                        GroupMemberRoleEnum.OWNER.getCode(),
                        GroupMemberRoleEnum.ADMIN.getCode()))
                .fetch(IM_GROUP_MEMBER.GROUP_ID));
    }

    @Override
    public List<GroupMember> findByGroupIdAndRole(String groupId, int roleLevel) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(dsl.selectFrom(IM_GROUP_MEMBER)
                .where(IM_GROUP_MEMBER.GROUP_ID.eq(groupId))
                .and(IM_GROUP_MEMBER.ROLE_LEVEL.eq(roleLevel))
                .fetch(JdbcGroupMemberRepository::toDomain));
    }

    @Override
    public List<String> findRoleUserIds(String groupId, int roleLevel) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(dsl.select(IM_GROUP_MEMBER.USER_ID)
                .from(IM_GROUP_MEMBER)
                .where(IM_GROUP_MEMBER.GROUP_ID.eq(groupId))
                .and(IM_GROUP_MEMBER.ROLE_LEVEL.eq(roleLevel))
                .fetch(IM_GROUP_MEMBER.USER_ID));
    }

    @Override
    public List<String> findMemberUserIds(String groupId) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(dsl.select(IM_GROUP_MEMBER.USER_ID)
                .from(IM_GROUP_MEMBER)
                .where(IM_GROUP_MEMBER.GROUP_ID.eq(groupId))
                .orderBy(IM_GROUP_MEMBER.ROLE_LEVEL.desc(), IM_GROUP_MEMBER.JOIN_TIME.asc())
                .fetch(IM_GROUP_MEMBER.USER_ID));
    }

    @Override
    public List<GroupMember> searchMembers(String keyword, String groupId, int limit, int offset) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return new ArrayList<>();
        }
        int pageSize = Math.max(1, limit <= 0 ? 50 : limit);
        int safeOffset = Math.max(0, offset);
        Condition filter = IM_GROUP_MEMBER.GROUP_ID.eq(groupId);
        if (!JdbcSqlSupport.isBlank(keyword)) {
            filter = filter.and(JooqSupport.lowerContains(IM_GROUP_MEMBER.NICKNAME, keyword));
        }
        return new ArrayList<>(dsl.selectFrom(IM_GROUP_MEMBER)
                .where(filter)
                .orderBy(IM_GROUP_MEMBER.ROLE_LEVEL.desc(), IM_GROUP_MEMBER.JOIN_TIME.asc())
                .limit(pageSize)
                .offset(safeOffset)
                .fetch(JdbcGroupMemberRepository::toDomain));
    }

    @Override
    public boolean existsByGroupAndUser(String groupId, String userId) {
        if (JdbcSqlSupport.isBlank(groupId) || JdbcSqlSupport.isBlank(userId)) {
            return false;
        }
        return dsl.fetchExists(dsl.selectOne()
                .from(IM_GROUP_MEMBER)
                .where(IM_GROUP_MEMBER.GROUP_ID.eq(groupId))
                .and(IM_GROUP_MEMBER.USER_ID.eq(userId)));
    }

    @Override
    public long countByGroupId(String groupId) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return 0L;
        }
        Long count = dsl.selectCount()
                .from(IM_GROUP_MEMBER)
                .where(IM_GROUP_MEMBER.GROUP_ID.eq(groupId))
                .fetchOne(0, Long.class);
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
        JooqCrudSupport.upsertBatch(
                dsl, upsertTemplate, valid.stream().map(JdbcGroupMemberRepository::toRecord).toList());
    }

    @Override
    public void updateFields(String groupId, String userId, Map<String, Object> fields) {
        if (JdbcSqlSupport.isBlank(groupId) || JdbcSqlSupport.isBlank(userId)
                || fields == null || fields.isEmpty()) {
            return;
        }
        Map<Field<?>, Object> updates = JdbcSqlSupport.buildJooqUpdateMap(fields, ALLOWED_FIELDS);
        if (updates.isEmpty()) {
            return;
        }
        dsl.update(IM_GROUP_MEMBER)
                .set(updates)
                .where(IM_GROUP_MEMBER.GROUP_ID.eq(groupId))
                .and(IM_GROUP_MEMBER.USER_ID.eq(userId))
                .execute();
    }

    @Override
    public void updateRoleLevel(String groupId, String userId, int roleLevel) {
        if (JdbcSqlSupport.isBlank(groupId) || JdbcSqlSupport.isBlank(userId)) {
            return;
        }
        dsl.update(IM_GROUP_MEMBER)
                .set(IM_GROUP_MEMBER.ROLE_LEVEL, roleLevel)
                .where(IM_GROUP_MEMBER.GROUP_ID.eq(groupId))
                .and(IM_GROUP_MEMBER.USER_ID.eq(userId))
                .execute();
    }

    @Override
    public void remove(String groupId, String userId) {
        if (JdbcSqlSupport.isBlank(groupId) || JdbcSqlSupport.isBlank(userId)) {
            return;
        }
        dsl.deleteFrom(IM_GROUP_MEMBER)
                .where(IM_GROUP_MEMBER.GROUP_ID.eq(groupId))
                .and(IM_GROUP_MEMBER.USER_ID.eq(userId))
                .execute();
    }

    @Override
    public void removeAll(String groupId, List<String> userIds) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return;
        }
        List<String> validUsers = JdbcSqlSupport.distinctNonBlank(userIds);
        if (validUsers.isEmpty()) {
            dsl.deleteFrom(IM_GROUP_MEMBER)
                    .where(IM_GROUP_MEMBER.GROUP_ID.eq(groupId))
                    .execute();
            return;
        }
        for (List<String> chunk : JdbcSqlSupport.chunked(validUsers)) {
            dsl.deleteFrom(IM_GROUP_MEMBER)
                    .where(IM_GROUP_MEMBER.GROUP_ID.eq(groupId))
                    .and(IM_GROUP_MEMBER.USER_ID.in(chunk))
                    .execute();
        }
    }

    private static ImGroupMemberRecord toRecord(GroupMember member) {
        ImGroupMemberRecord rec = new ImGroupMemberRecord();
        rec.setGroupId(member.getGroupId());
        rec.setUserId(member.getUserId());
        rec.setNickname(member.getNickname());
        rec.setAvatarUrl(member.getAvatarUrl());
        rec.setRoleLevel(member.getRoleLevel() != null
                ? member.getRoleLevel().getCode()
                : GroupMemberRoleEnum.MEMBER.getCode());
        rec.setJoinSource(member.getJoinSource());
        rec.setInviterUserId(member.getInviterUserId());
        rec.setOperatorUserId(member.getOperatorUserId());
        rec.setMuteEndTime(member.getMuteEndTime());
        rec.setEx(member.getEx());
        rec.setJoinTime(member.getJoinTime());
        return rec;
    }

    private static GroupMember toDomain(ImGroupMemberRecord rec) {
        GroupMember member = new GroupMember();
        member.setId(rec.getGroupId() + ":" + rec.getUserId());
        member.setGroupId(rec.getGroupId());
        member.setUserId(rec.getUserId());
        member.setNickname(rec.getNickname());
        member.setAvatarUrl(rec.getAvatarUrl());
        member.setRoleLevel(GroupMemberRoleEnum.fromCode(JooqSupport.intOrZero(rec.getRoleLevel())));
        member.setJoinSource(JooqSupport.intOrZero(rec.getJoinSource()));
        member.setInviterUserId(rec.getInviterUserId());
        member.setOperatorUserId(rec.getOperatorUserId());
        member.setMuteEndTime(JooqSupport.longOrZero(rec.getMuteEndTime()));
        member.setEx(rec.getEx());
        member.setJoinTime(JooqSupport.longOrZero(rec.getJoinTime()));
        return member;
    }
}
