package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.User;
import com.cheeseocean.im.common.core.business.repository.UserRepository;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImUserRecord;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Query;
import org.jooq.Record2;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_USER;

/**
 * {@link UserRepository} 的 jOOQ 关系型共享实现。
 *
 * @author xxxcrel
 */
public class JdbcUserRepository implements UserRepository {

    private static final int NOTIFICATION_ACCOUNT_MIN_LEVEL = 2;

    private static final Map<String, Field<?>> ALLOWED_FIELDS = Map.of(
            "nickname", IM_USER.NICKNAME,
            "avatarUrl", IM_USER.AVATAR_URL,
            "faceUrl", IM_USER.AVATAR_URL,
            "ex", IM_USER.EX,
            "appManagerLevel", IM_USER.APP_MANAGER_LEVEL,
            "receiveOpt", IM_USER.RECEIVE_OPT,
            "createTime", IM_USER.CREATE_TIME
    );

    private final DSLContext dsl;
    private final Query upsertTemplate;

    public JdbcUserRepository(DSLContext dsl) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.upsertTemplate = JooqCrudSupport.buildUpsertTemplate(dsl, IM_USER, IM_USER.CREATE_TIME);
    }

    @Override
    public Optional<User> findById(String userId) {
        if (JdbcSqlSupport.isBlank(userId)) {
            return Optional.empty();
        }
        ImUserRecord rec = dsl.selectFrom(IM_USER)
                .where(IM_USER.USER_ID.eq(userId))
                .fetchOne();
        return rec == null ? Optional.empty() : Optional.of(toDomain(rec));
    }

    @Override
    public List<User> findByIds(List<String> userIds) {
        List<String> validIds = JdbcSqlSupport.distinctNonBlank(userIds);
        if (validIds.isEmpty()) {
            return new ArrayList<>();
        }
        List<User> results = new ArrayList<>(validIds.size());
        for (List<String> chunk : JdbcSqlSupport.chunked(validIds)) {
            results.addAll(dsl.selectFrom(IM_USER)
                    .where(IM_USER.USER_ID.in(chunk))
                    .fetch(JdbcUserRepository::toDomain));
        }
        return results;
    }

    @Override
    public void saveAll(List<User> users) {
        if (users == null || users.isEmpty()) {
            return;
        }
        List<User> valid = new ArrayList<>(users.stream()
                .filter(u -> u != null && !JdbcSqlSupport.isBlank(u.getUserId()))
                .toList());
        if (valid.isEmpty()) {
            return;
        }
        valid.sort(Comparator.comparing(User::getUserId));
        JooqCrudSupport.upsertBatch(dsl, upsertTemplate, valid.stream().map(JdbcUserRepository::toRecord).toList());
    }

    @Override
    public void updateFields(String userId, Map<String, Object> fields) {
        if (JdbcSqlSupport.isBlank(userId) || fields == null || fields.isEmpty()) {
            return;
        }
        Map<Field<?>, Object> updates = JdbcSqlSupport.buildJooqUpdateMap(fields, ALLOWED_FIELDS);
        if (updates.isEmpty()) {
            return;
        }
        dsl.update(IM_USER)
                .set(updates)
                .where(IM_USER.USER_ID.eq(userId))
                .execute();
    }

    @Override
    public boolean exists(String userId) {
        if (JdbcSqlSupport.isBlank(userId)) {
            return false;
        }
        return dsl.fetchExists(dsl.selectOne().from(IM_USER).where(IM_USER.USER_ID.eq(userId)));
    }

    @Override
    public List<User> findByNickname(String nickname) {
        if (JdbcSqlSupport.isBlank(nickname)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(dsl.selectFrom(IM_USER)
                .where(JooqSupport.lowerContains(IM_USER.NICKNAME, nickname))
                .limit(200)
                .fetch(JdbcUserRepository::toDomain));
    }

    @Override
    public List<User> findByAppManagerLevelGte(int level) {
        return new ArrayList<>(dsl.selectFrom(IM_USER)
                .where(IM_USER.APP_MANAGER_LEVEL.ge(level))
                .fetch(JdbcUserRepository::toDomain));
    }

    @Override
    public List<User> pageAll(int limit, int offset) {
        int pageSize = Math.max(1, limit);
        int safeOffset = Math.max(0, offset);
        return new ArrayList<>(dsl.selectFrom(IM_USER)
                .where(IM_USER.APP_MANAGER_LEVEL.lt(NOTIFICATION_ACCOUNT_MIN_LEVEL))
                .orderBy(IM_USER.CREATE_TIME.desc())
                .limit(pageSize)
                .offset(safeOffset)
                .fetch(JdbcUserRepository::toDomain));
    }

    @Override
    public long countAll() {
        Long count = dsl.selectCount()
                .from(IM_USER)
                .where(IM_USER.APP_MANAGER_LEVEL.lt(NOTIFICATION_ACCOUNT_MIN_LEVEL))
                .fetchOne(0, Long.class);
        return count == null ? 0L : count;
    }

    @Override
    public List<User> pageByKeyword(String keyword, int limit, int offset) {
        int pageSize = Math.max(1, limit);
        int safeOffset = Math.max(0, offset);
        if (JdbcSqlSupport.isBlank(keyword)) {
            return pageAll(pageSize, safeOffset);
        }
        Condition match = IM_USER.USER_ID.eq(keyword).or(JooqSupport.lowerContains(IM_USER.NICKNAME, keyword));
        return dsl.selectFrom(IM_USER)
                .where(IM_USER.APP_MANAGER_LEVEL.lt(NOTIFICATION_ACCOUNT_MIN_LEVEL))
                .and(match)
                .orderBy(IM_USER.CREATE_TIME.desc())
                .limit(pageSize)
                .offset(safeOffset)
                .fetch(JdbcUserRepository::toDomain);
    }

    @Override
    public long countByKeyword(String keyword) {
        if (JdbcSqlSupport.isBlank(keyword)) {
            return countAll();
        }
        Condition match = IM_USER.USER_ID.eq(keyword).or(JooqSupport.lowerContains(IM_USER.NICKNAME, keyword));
        Long count = dsl.selectCount()
                .from(IM_USER)
                .where(IM_USER.APP_MANAGER_LEVEL.lt(NOTIFICATION_ACCOUNT_MIN_LEVEL))
                .and(match)
                .fetchOne(0, Long.class);
        return count == null ? 0L : count;
    }

    @Override
    public List<String> findAllUserIds(int limit, int offset) {
        int pageSize = Math.max(1, limit);
        int safeOffset = Math.max(0, offset);
        return new ArrayList<>(dsl.select(IM_USER.USER_ID)
                .from(IM_USER)
                .orderBy(IM_USER.CREATE_TIME.asc())
                .limit(pageSize)
                .offset(safeOffset)
                .fetch(IM_USER.USER_ID));
    }

    @Override
    public List<String> findExistingUserIds(List<String> userIds) {
        List<String> validIds = JdbcSqlSupport.distinctNonBlank(userIds);
        if (validIds.isEmpty()) {
            return new ArrayList<>();
        }
        List<String> results = new ArrayList<>(validIds.size());
        for (List<String> chunk : JdbcSqlSupport.chunked(validIds)) {
            results.addAll(dsl.select(IM_USER.USER_ID)
                    .from(IM_USER)
                    .where(IM_USER.USER_ID.in(chunk))
                    .fetch(IM_USER.USER_ID));
        }
        return results;
    }

    @Override
    public List<User> pageNotificationAccounts(String keyword, Integer appManagerLevel, int limit, int offset) {
        int minLevel = appManagerLevel != null ? appManagerLevel : NOTIFICATION_ACCOUNT_MIN_LEVEL;
        int pageSize = Math.max(1, limit);
        int safeOffset = Math.max(0, offset);
        Condition filter = IM_USER.APP_MANAGER_LEVEL.ge(minLevel);
        if (!JdbcSqlSupport.isBlank(keyword)) {
            filter = filter.and(IM_USER.USER_ID.eq(keyword).or(JooqSupport.lowerContains(IM_USER.NICKNAME, keyword)));
        }
        return new ArrayList<>(dsl.selectFrom(IM_USER)
                .where(filter)
                .orderBy(IM_USER.CREATE_TIME.desc())
                .limit(pageSize)
                .offset(safeOffset)
                .fetch(JdbcUserRepository::toDomain));
    }

    @Override
    public int getGlobalReceiveOption(String userId) {
        return findById(userId).map(User::getReceiveOpt).orElse(0);
    }

    @Override
    public Map<String, Integer> getGlobalReceiveOptionsBatch(Collection<String> userIds) {
        List<String> validIds = JdbcSqlSupport.distinctNonBlank(userIds);
        if (validIds.isEmpty()) {
            return Map.of();
        }
        Map<String, Integer> result = new LinkedHashMap<>(validIds.size());
        for (List<String> chunk : JdbcSqlSupport.chunked(validIds)) {
            for (Record2<String, Integer> row : dsl.select(IM_USER.USER_ID, IM_USER.RECEIVE_OPT)
                    .from(IM_USER)
                    .where(IM_USER.USER_ID.in(chunk))
                    .fetch()) {
                result.put(row.value1(), JooqSupport.intOrZero(row.value2()));
            }
        }
        return result;
    }

    private static ImUserRecord toRecord(User user) {
        ImUserRecord rec = new ImUserRecord();
        rec.setUserId(user.getUserId());
        rec.setNickname(user.getNickname());
        rec.setAvatarUrl(user.getAvatarUrl());
        rec.setEx(user.getEx());
        rec.setAppManagerLevel(user.getAppManagerLevel());
        rec.setReceiveOpt(user.getReceiveOpt());
        rec.setCreateTime(user.getCreateTime());
        return rec;
    }

    private static User toDomain(ImUserRecord rec) {
        User user = new User();
        user.setUserId(rec.getUserId());
        user.setNickname(rec.getNickname());
        user.setAvatarUrl(rec.getAvatarUrl());
        user.setEx(rec.getEx());
        user.setAppManagerLevel(JooqSupport.intOrZero(rec.getAppManagerLevel()));
        user.setReceiveOpt(JooqSupport.intOrZero(rec.getReceiveOpt()));
        user.setCreateTime(JooqSupport.longOrZero(rec.getCreateTime()));
        return user;
    }
}
