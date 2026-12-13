package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.Friendship;
import com.cheeseocean.im.common.core.business.repository.FriendshipRepository;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImFriendshipRecord;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Query;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_FRIENDSHIP;

/**
 * {@link FriendshipRepository} 的 jOOQ 关系型共享实现。
 *
 * @author xxxcrel
 */
public class JdbcFriendshipRepository implements FriendshipRepository {

    private static final Map<String, Field<?>> ALLOWED_FIELDS = Map.of(
            "remark", IM_FRIENDSHIP.REMARK,
            "addSource", IM_FRIENDSHIP.ADD_SOURCE,
            "operatorUserId", IM_FRIENDSHIP.OPERATOR_USER_ID,
            "operatorId", IM_FRIENDSHIP.OPERATOR_USER_ID,
            "isPinned", IM_FRIENDSHIP.IS_PINNED,
            "pinned", IM_FRIENDSHIP.IS_PINNED,
            "ex", IM_FRIENDSHIP.EX,
            "createdAt", IM_FRIENDSHIP.CREATED_AT
    );

    private final DSLContext dsl;
    private final Query upsertTemplate;

    public JdbcFriendshipRepository(DSLContext dsl) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.upsertTemplate = JooqCrudSupport.buildUpsertTemplate(dsl, IM_FRIENDSHIP, IM_FRIENDSHIP.CREATED_AT);
    }

    @Override
    public void saveAll(List<Friendship> friendships) {
        if (friendships == null || friendships.isEmpty()) {
            return;
        }
        List<Friendship> valid = new ArrayList<>(friendships.stream()
                .filter(f -> f != null
                        && !JdbcSqlSupport.isBlank(f.getUserId())
                        && !JdbcSqlSupport.isBlank(f.getFriendId()))
                .toList());
        if (valid.isEmpty()) {
            return;
        }
        valid.sort(Comparator.comparing(Friendship::getUserId).thenComparing(Friendship::getFriendId));
        JooqCrudSupport.upsertBatch(
                dsl, upsertTemplate, valid.stream().map(JdbcFriendshipRepository::toRecord).toList());
    }

    @Override
    public void delete(String ownerUserId, List<String> friendUserIds) {
        List<String> validFriends = JdbcSqlSupport.distinctNonBlank(friendUserIds);
        if (JdbcSqlSupport.isBlank(ownerUserId) || validFriends.isEmpty()) {
            return;
        }
        for (List<String> chunk : JdbcSqlSupport.chunked(validFriends)) {
            dsl.deleteFrom(IM_FRIENDSHIP)
                    .where(IM_FRIENDSHIP.OWNER_USER_ID.eq(ownerUserId))
                    .and(IM_FRIENDSHIP.FRIEND_USER_ID.in(chunk))
                    .execute();
        }
    }

    @Override
    public void updateFields(String ownerUserId, String friendUserId, Map<String, Object> fields) {
        if (JdbcSqlSupport.isBlank(ownerUserId) || JdbcSqlSupport.isBlank(friendUserId)
                || fields == null || fields.isEmpty()) {
            return;
        }
        Map<Field<?>, Object> updates = JdbcSqlSupport.buildJooqUpdateMap(fields, ALLOWED_FIELDS);
        if (updates.isEmpty()) {
            return;
        }
        dsl.update(IM_FRIENDSHIP)
                .set(updates)
                .where(IM_FRIENDSHIP.OWNER_USER_ID.eq(ownerUserId))
                .and(IM_FRIENDSHIP.FRIEND_USER_ID.eq(friendUserId))
                .execute();
    }

    @Override
    public void updateBatchFields(String ownerUserId, List<String> friendUserIds, Map<String, Object> fields) {
        List<String> validFriends = JdbcSqlSupport.distinctNonBlank(friendUserIds);
        if (JdbcSqlSupport.isBlank(ownerUserId) || validFriends.isEmpty() || fields == null || fields.isEmpty()) {
            return;
        }
        Map<Field<?>, Object> updates = JdbcSqlSupport.buildJooqUpdateMap(fields, ALLOWED_FIELDS);
        if (updates.isEmpty()) {
            return;
        }
        for (List<String> chunk : JdbcSqlSupport.chunked(validFriends)) {
            dsl.update(IM_FRIENDSHIP)
                    .set(updates)
                    .where(IM_FRIENDSHIP.OWNER_USER_ID.eq(ownerUserId))
                    .and(IM_FRIENDSHIP.FRIEND_USER_ID.in(chunk))
                    .execute();
        }
    }

    @Override
    public Friendship find(String ownerUserId, String friendUserId) {
        if (JdbcSqlSupport.isBlank(ownerUserId) || JdbcSqlSupport.isBlank(friendUserId)) {
            return null;
        }
        ImFriendshipRecord rec = dsl.selectFrom(IM_FRIENDSHIP)
                .where(IM_FRIENDSHIP.OWNER_USER_ID.eq(ownerUserId))
                .and(IM_FRIENDSHIP.FRIEND_USER_ID.eq(friendUserId))
                .fetchOne();
        return rec == null ? null : toDomain(rec);
    }

    @Override
    public List<Friendship> findFriends(String ownerUserId, List<String> friendUserIds) {
        List<String> validFriends = JdbcSqlSupport.distinctNonBlank(friendUserIds);
        if (JdbcSqlSupport.isBlank(ownerUserId) || validFriends.isEmpty()) {
            return new ArrayList<>();
        }
        List<Friendship> results = new ArrayList<>(validFriends.size());
        for (List<String> chunk : JdbcSqlSupport.chunked(validFriends)) {
            results.addAll(dsl.selectFrom(IM_FRIENDSHIP)
                    .where(IM_FRIENDSHIP.OWNER_USER_ID.eq(ownerUserId))
                    .and(IM_FRIENDSHIP.FRIEND_USER_ID.in(chunk))
                    .fetch(JdbcFriendshipRepository::toDomain));
        }
        return results;
    }

    @Override
    public List<Friendship> findReverseFriends(String friendUserId, List<String> ownerUserIds) {
        List<String> validOwners = JdbcSqlSupport.distinctNonBlank(ownerUserIds);
        if (JdbcSqlSupport.isBlank(friendUserId) || validOwners.isEmpty()) {
            return new ArrayList<>();
        }
        List<Friendship> results = new ArrayList<>(validOwners.size());
        for (List<String> chunk : JdbcSqlSupport.chunked(validOwners)) {
            results.addAll(dsl.selectFrom(IM_FRIENDSHIP)
                    .where(IM_FRIENDSHIP.FRIEND_USER_ID.eq(friendUserId))
                    .and(IM_FRIENDSHIP.OWNER_USER_ID.in(chunk))
                    .fetch(JdbcFriendshipRepository::toDomain));
        }
        return results;
    }

    @Override
    public List<Friendship> findOwnerFriends(String ownerUserId, int limit, int offset) {
        if (JdbcSqlSupport.isBlank(ownerUserId)) {
            return List.of();
        }
        int safeOffset = Math.max(0, offset);
        return dsl.selectFrom(IM_FRIENDSHIP)
                .where(IM_FRIENDSHIP.OWNER_USER_ID.eq(ownerUserId))
                .orderBy(IM_FRIENDSHIP.IS_PINNED.desc(), IM_FRIENDSHIP.CREATED_AT.desc())
                .limit(limit > 0 ? limit : Integer.MAX_VALUE)
                .offset(safeOffset)
                .fetch(JdbcFriendshipRepository::toDomain);
    }

    @Override
    public List<String> findOwnerFriendUserIds(String ownerUserId, int limit) {
        if (JdbcSqlSupport.isBlank(ownerUserId)) {
            return List.of();
        }
        var query = dsl.select(IM_FRIENDSHIP.FRIEND_USER_ID)
                .from(IM_FRIENDSHIP)
                .where(IM_FRIENDSHIP.OWNER_USER_ID.eq(ownerUserId))
                .orderBy(IM_FRIENDSHIP.IS_PINNED.desc(), IM_FRIENDSHIP.CREATED_AT.desc());
        if (limit > 0) {
            return query.limit(limit).fetch(IM_FRIENDSHIP.FRIEND_USER_ID);
        }
        return query.fetch(IM_FRIENDSHIP.FRIEND_USER_ID);
    }

    @Override
    public List<String> findOwnersByFriendUserId(String friendUserId) {
        if (JdbcSqlSupport.isBlank(friendUserId)) {
            return List.of();
        }
        return dsl.select(IM_FRIENDSHIP.OWNER_USER_ID)
                .from(IM_FRIENDSHIP)
                .where(IM_FRIENDSHIP.FRIEND_USER_ID.eq(friendUserId))
                .fetch(IM_FRIENDSHIP.OWNER_USER_ID);
    }

    private static ImFriendshipRecord toRecord(Friendship friendship) {
        ImFriendshipRecord rec = new ImFriendshipRecord();
        rec.setOwnerUserId(friendship.getUserId());
        rec.setFriendUserId(friendship.getFriendId());
        rec.setRemark(friendship.getRemark());
        rec.setAddSource(friendship.getAddSource());
        rec.setOperatorUserId(friendship.getOperatorId());
        rec.setIsPinned(friendship.isPinned());
        rec.setEx(friendship.getEx());
        rec.setCreatedAt(friendship.getCreatedAt());
        return rec;
    }

    private static Friendship toDomain(ImFriendshipRecord rec) {
        Friendship friendship = new Friendship();
        friendship.setId(rec.getOwnerUserId() + ":" + rec.getFriendUserId());
        friendship.setUserId(rec.getOwnerUserId());
        friendship.setFriendId(rec.getFriendUserId());
        friendship.setRemark(rec.getRemark());
        friendship.setAddSource(JooqSupport.intOrZero(rec.getAddSource()));
        friendship.setOperatorId(rec.getOperatorUserId());
        friendship.setPinned(JooqSupport.boolOrFalse(rec.getIsPinned()));
        friendship.setEx(rec.getEx());
        friendship.setCreatedAt(JooqSupport.longOrZero(rec.getCreatedAt()));
        return friendship;
    }
}
