package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.core.business.repository.RepositoryLimits;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImUserConversationRecord;
import org.jooq.BatchBindStep;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Query;
import org.jooq.impl.DSL;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_USER_CONVERSATION;

/**
 * {@link UserConversationRepository} 的 jOOQ 关系型共享实现。
 *
 * @author xxxcrel
 */
public class JdbcUserConversationRepository implements UserConversationRepository {

    private static final Map<String, Field<?>> ALLOWED_FIELDS = Map.ofEntries(
            Map.entry("conversationType", IM_USER_CONVERSATION.CONVERSATION_TYPE),
            Map.entry("chatType", IM_USER_CONVERSATION.CONVERSATION_TYPE),
            Map.entry("targetId", IM_USER_CONVERSATION.TARGET_ID),
            Map.entry("receiveOpt", IM_USER_CONVERSATION.RECEIVE_OPT),
            Map.entry("unreadCount", IM_USER_CONVERSATION.UNREAD_COUNT),
            Map.entry("pinned", IM_USER_CONVERSATION.PINNED),
            Map.entry("attachedInfo", IM_USER_CONVERSATION.ATTACHED_INFO),
            Map.entry("groupAtType", IM_USER_CONVERSATION.GROUP_AT_TYPE),
            Map.entry("autoCleanup", IM_USER_CONVERSATION.AUTO_CLEANUP),
            Map.entry("autoCleanupCycle", IM_USER_CONVERSATION.AUTO_CLEANUP_CYCLE),
            Map.entry("cleanupCycle", IM_USER_CONVERSATION.AUTO_CLEANUP_CYCLE),
            Map.entry("latestCleanupTime", IM_USER_CONVERSATION.LATEST_CLEANUP_TIME),
            Map.entry("createdAt", IM_USER_CONVERSATION.CREATED_AT),
            Map.entry("updatedAt", IM_USER_CONVERSATION.UPDATED_AT)
    );

    private final DSLContext dsl;
    private final Query upsertTemplate;
    private final Query insertIgnoreTemplate;
    private final Query resetUnreadTemplate;

    public JdbcUserConversationRepository(DSLContext dsl) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.upsertTemplate = dsl.insertInto(
                        IM_USER_CONVERSATION,
                        IM_USER_CONVERSATION.OWNER_USER_ID,
                        IM_USER_CONVERSATION.CONVERSATION_ID,
                        IM_USER_CONVERSATION.CONVERSATION_TYPE,
                        IM_USER_CONVERSATION.TARGET_ID,
                        IM_USER_CONVERSATION.RECEIVE_OPT,
                        IM_USER_CONVERSATION.UNREAD_COUNT,
                        IM_USER_CONVERSATION.PINNED,
                        IM_USER_CONVERSATION.ATTACHED_INFO,
                        IM_USER_CONVERSATION.GROUP_AT_TYPE,
                        IM_USER_CONVERSATION.AUTO_CLEANUP,
                        IM_USER_CONVERSATION.AUTO_CLEANUP_CYCLE,
                        IM_USER_CONVERSATION.LATEST_CLEANUP_TIME,
                        IM_USER_CONVERSATION.CREATED_AT,
                        IM_USER_CONVERSATION.UPDATED_AT)
                .values((String) null, null, null, null, null, null, null, null, null, null, null, null, null, null)
                .onConflict(IM_USER_CONVERSATION.OWNER_USER_ID, IM_USER_CONVERSATION.CONVERSATION_ID)
                .doUpdate()
                .set(IM_USER_CONVERSATION.CONVERSATION_TYPE, DSL.excluded(IM_USER_CONVERSATION.CONVERSATION_TYPE))
                .set(IM_USER_CONVERSATION.TARGET_ID, DSL.excluded(IM_USER_CONVERSATION.TARGET_ID))
                .set(IM_USER_CONVERSATION.RECEIVE_OPT, DSL.excluded(IM_USER_CONVERSATION.RECEIVE_OPT))
                .set(IM_USER_CONVERSATION.UNREAD_COUNT, DSL.excluded(IM_USER_CONVERSATION.UNREAD_COUNT))
                .set(IM_USER_CONVERSATION.PINNED, DSL.excluded(IM_USER_CONVERSATION.PINNED))
                .set(IM_USER_CONVERSATION.ATTACHED_INFO, DSL.excluded(IM_USER_CONVERSATION.ATTACHED_INFO))
                .set(IM_USER_CONVERSATION.GROUP_AT_TYPE, DSL.excluded(IM_USER_CONVERSATION.GROUP_AT_TYPE))
                .set(IM_USER_CONVERSATION.AUTO_CLEANUP, DSL.excluded(IM_USER_CONVERSATION.AUTO_CLEANUP))
                .set(IM_USER_CONVERSATION.AUTO_CLEANUP_CYCLE, DSL.excluded(IM_USER_CONVERSATION.AUTO_CLEANUP_CYCLE))
                .set(IM_USER_CONVERSATION.LATEST_CLEANUP_TIME, DSL.excluded(IM_USER_CONVERSATION.LATEST_CLEANUP_TIME))
                .set(IM_USER_CONVERSATION.UPDATED_AT, DSL.excluded(IM_USER_CONVERSATION.UPDATED_AT));
        this.insertIgnoreTemplate = JooqSupport.insertIgnore(
                dsl,
                dsl.insertInto(
                                IM_USER_CONVERSATION,
                                IM_USER_CONVERSATION.OWNER_USER_ID,
                                IM_USER_CONVERSATION.CONVERSATION_ID,
                                IM_USER_CONVERSATION.CONVERSATION_TYPE,
                                IM_USER_CONVERSATION.TARGET_ID,
                                IM_USER_CONVERSATION.RECEIVE_OPT,
                                IM_USER_CONVERSATION.UNREAD_COUNT,
                                IM_USER_CONVERSATION.PINNED,
                                IM_USER_CONVERSATION.ATTACHED_INFO,
                                IM_USER_CONVERSATION.GROUP_AT_TYPE,
                                IM_USER_CONVERSATION.AUTO_CLEANUP,
                                IM_USER_CONVERSATION.AUTO_CLEANUP_CYCLE,
                                IM_USER_CONVERSATION.LATEST_CLEANUP_TIME,
                                IM_USER_CONVERSATION.CREATED_AT,
                                IM_USER_CONVERSATION.UPDATED_AT)
                        .values((String) null, null, null, null, null, null, null, null, null, null, null, null, null, null),
                IM_USER_CONVERSATION.OWNER_USER_ID);
        this.resetUnreadTemplate = dsl.update(IM_USER_CONVERSATION)
                .set(IM_USER_CONVERSATION.UNREAD_COUNT, 0)
                .set(IM_USER_CONVERSATION.UPDATED_AT, (Long) null)
                .where(IM_USER_CONVERSATION.OWNER_USER_ID.eq((String) null))
                .and(IM_USER_CONVERSATION.CONVERSATION_ID.eq((String) null));
    }

    @Override
    public void createIfAbsent(UserConversation conversation) {
        if (conversation == null
                || JdbcSqlSupport.isBlank(conversation.getOwnerUserId())
                || JdbcSqlSupport.isBlank(conversation.getConversationId())) {
            return;
        }
        long now = effectiveTimestamp(conversation.getCreatedAt(), conversation.getUpdatedAt());
        long createdAt = conversation.getCreatedAt() > 0L ? conversation.getCreatedAt() : now;
        long updatedAt = conversation.getUpdatedAt() > 0L ? conversation.getUpdatedAt() : now;
        JooqSupport.insertIgnore(
                        dsl,
                        dsl.insertInto(
                                        IM_USER_CONVERSATION,
                                        IM_USER_CONVERSATION.OWNER_USER_ID,
                                        IM_USER_CONVERSATION.CONVERSATION_ID,
                                        IM_USER_CONVERSATION.CONVERSATION_TYPE,
                                        IM_USER_CONVERSATION.TARGET_ID,
                                        IM_USER_CONVERSATION.RECEIVE_OPT,
                                        IM_USER_CONVERSATION.UNREAD_COUNT,
                                        IM_USER_CONVERSATION.PINNED,
                                        IM_USER_CONVERSATION.ATTACHED_INFO,
                                        IM_USER_CONVERSATION.GROUP_AT_TYPE,
                                        IM_USER_CONVERSATION.AUTO_CLEANUP,
                                        IM_USER_CONVERSATION.AUTO_CLEANUP_CYCLE,
                                        IM_USER_CONVERSATION.LATEST_CLEANUP_TIME,
                                        IM_USER_CONVERSATION.CREATED_AT,
                                        IM_USER_CONVERSATION.UPDATED_AT)
                                .values(
                                        conversation.getOwnerUserId(),
                                        conversation.getConversationId(),
                                        conversation.getChatType(),
                                        conversation.getTargetId(),
                                        conversation.getReceiveOpt(),
                                        conversation.getUnreadCount(),
                                        conversation.isPinned(),
                                        conversation.getAttachedInfo(),
                                        conversation.getGroupAtType(),
                                        conversation.isAutoCleanup(),
                                        conversation.getCleanupCycle(),
                                        conversation.getLatestCleanupTime(),
                                        createdAt,
                                        updatedAt),
                        IM_USER_CONVERSATION.OWNER_USER_ID)
                .execute();
    }

    @Override
    public void createIfAbsentBatch(List<UserConversation> conversations) {
        if (conversations == null || conversations.isEmpty()) {
            return;
        }
        List<UserConversation> valid = new ArrayList<>(conversations.stream()
                .filter(c -> c != null
                        && !JdbcSqlSupport.isBlank(c.getOwnerUserId())
                        && !JdbcSqlSupport.isBlank(c.getConversationId()))
                .toList());
        if (valid.isEmpty()) {
            return;
        }
        valid.sort(Comparator.comparing(UserConversation::getOwnerUserId)
                .thenComparing(UserConversation::getConversationId));
        BatchBindStep batch = dsl.batch(insertIgnoreTemplate);
        for (UserConversation conversation : valid) {
            long now = effectiveTimestamp(conversation.getCreatedAt(), conversation.getUpdatedAt());
            long createdAt = conversation.getCreatedAt() > 0L ? conversation.getCreatedAt() : now;
            long updatedAt = conversation.getUpdatedAt() > 0L ? conversation.getUpdatedAt() : now;
            batch.bind(
                    conversation.getOwnerUserId(),
                    conversation.getConversationId(),
                    conversation.getChatType(),
                    conversation.getTargetId(),
                    conversation.getReceiveOpt(),
                    conversation.getUnreadCount(),
                    conversation.isPinned(),
                    conversation.getAttachedInfo(),
                    conversation.getGroupAtType(),
                    conversation.isAutoCleanup(),
                    conversation.getCleanupCycle(),
                    conversation.getLatestCleanupTime(),
                    createdAt,
                    updatedAt);
        }
        batch.execute();
    }

    @Override
    public void saveAll(List<UserConversation> conversations) {
        if (conversations == null || conversations.isEmpty()) {
            return;
        }
        List<UserConversation> valid = new ArrayList<>(conversations.stream()
                .filter(c -> c != null
                        && !JdbcSqlSupport.isBlank(c.getOwnerUserId())
                        && !JdbcSqlSupport.isBlank(c.getConversationId()))
                .toList());
        if (valid.isEmpty()) {
            return;
        }
        valid.sort(Comparator.comparing(UserConversation::getOwnerUserId)
                .thenComparing(UserConversation::getConversationId));
        long now = System.currentTimeMillis();
        for (List<UserConversation> chunk : JdbcSqlSupport.chunked(valid, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
            BatchBindStep batch = dsl.batch(upsertTemplate);
            for (UserConversation c : chunk) {
                batch.bind(
                        c.getOwnerUserId(),
                        c.getConversationId(),
                        c.getChatType(),
                        c.getTargetId(),
                        c.getReceiveOpt(),
                        c.getUnreadCount(),
                        c.isPinned(),
                        c.getAttachedInfo(),
                        c.getGroupAtType(),
                        c.isAutoCleanup(),
                        c.getCleanupCycle(),
                        c.getLatestCleanupTime(),
                        c.getCreatedAt() > 0L ? c.getCreatedAt() : now,
                        c.getUpdatedAt() > 0L ? c.getUpdatedAt() : now);
            }
            batch.execute();
        }
    }

    @Override
    public void updateFields(String ownerUserId, String conversationId, Map<String, Object> fields) {
        if (JdbcSqlSupport.isBlank(ownerUserId) || JdbcSqlSupport.isBlank(conversationId)
                || fields == null || fields.isEmpty()) {
            return;
        }
        Map<Field<?>, Object> validated = JdbcSqlSupport.buildJooqUpdateMap(fields, ALLOWED_FIELDS);
        if (validated.isEmpty()) {
            return;
        }
        Map<Field<?>, Object> merged = new LinkedHashMap<>(validated);
        merged.put(IM_USER_CONVERSATION.UPDATED_AT, System.currentTimeMillis());
        dsl.update(IM_USER_CONVERSATION)
                .set(merged)
                .where(IM_USER_CONVERSATION.OWNER_USER_ID.eq(ownerUserId))
                .and(IM_USER_CONVERSATION.CONVERSATION_ID.eq(conversationId))
                .execute();
    }

    @Override
    public void updateBatchFields(List<String> ownerUserIds, String conversationId, Map<String, Object> fields) {
        List<String> validOwners = JdbcSqlSupport.distinctNonBlank(ownerUserIds);
        if (validOwners.isEmpty() || JdbcSqlSupport.isBlank(conversationId) || fields == null || fields.isEmpty()) {
            return;
        }
        Map<Field<?>, Object> validated = JdbcSqlSupport.buildJooqUpdateMap(fields, ALLOWED_FIELDS);
        if (validated.isEmpty()) {
            return;
        }
        validOwners.sort(String::compareTo);
        Map<Field<?>, Object> merged = new LinkedHashMap<>(validated);
        merged.put(IM_USER_CONVERSATION.UPDATED_AT, System.currentTimeMillis());
        for (List<String> chunk : JdbcSqlSupport.chunked(validOwners)) {
            JdbcSqlSupport.executeWithDeadlockRetry(() -> dsl.update(IM_USER_CONVERSATION)
                    .set(merged)
                    .where(IM_USER_CONVERSATION.CONVERSATION_ID.eq(conversationId))
                    .and(IM_USER_CONVERSATION.OWNER_USER_ID.in(chunk))
                    .execute());
        }
    }

    @Override
    public void resetUnreadCountBatch(List<ConversationKey> keys) {
        if (keys == null || keys.isEmpty()) {
            return;
        }
        List<ConversationKey> valid = new ArrayList<>(keys.stream()
                .filter(k -> k != null
                        && !JdbcSqlSupport.isBlank(k.ownerUserId())
                        && !JdbcSqlSupport.isBlank(k.conversationId()))
                .toList());
        if (valid.isEmpty()) {
            return;
        }
        valid.sort(Comparator.comparing(ConversationKey::ownerUserId)
                .thenComparing(ConversationKey::conversationId));
        long now = System.currentTimeMillis();
        for (List<ConversationKey> chunk : JdbcSqlSupport.chunked(valid, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
            BatchBindStep batch = dsl.batch(resetUnreadTemplate);
            for (ConversationKey key : chunk) {
                batch.bind(0, now, key.ownerUserId(), key.conversationId());
            }
            batch.execute();
        }
    }

    @Override
    public void delete(String ownerUserId, String conversationId) {
        if (JdbcSqlSupport.isBlank(ownerUserId) || JdbcSqlSupport.isBlank(conversationId)) {
            return;
        }
        dsl.deleteFrom(IM_USER_CONVERSATION)
                .where(IM_USER_CONVERSATION.OWNER_USER_ID.eq(ownerUserId))
                .and(IM_USER_CONVERSATION.CONVERSATION_ID.eq(conversationId))
                .execute();
    }

    @Override
    public UserConversation findOne(String ownerUserId, String conversationId) {
        if (JdbcSqlSupport.isBlank(ownerUserId) || JdbcSqlSupport.isBlank(conversationId)) {
            return null;
        }
        ImUserConversationRecord rec = dsl.selectFrom(IM_USER_CONVERSATION)
                .where(IM_USER_CONVERSATION.OWNER_USER_ID.eq(ownerUserId))
                .and(IM_USER_CONVERSATION.CONVERSATION_ID.eq(conversationId))
                .fetchOne();
        return rec == null ? null : toDomain(rec);
    }

    /** 全量拉取安全上限，避免极端账号（如客服/机器人）无界装载会话导致内存放大。 */
    static final int MAX_FIND_ALL_LIMIT = RepositoryLimits.MAX_CONVERSATIONS_PER_USER;

    @Override
    public List<UserConversation> findAll(String ownerUserId) {
        if (JdbcSqlSupport.isBlank(ownerUserId)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(dsl.selectFrom(IM_USER_CONVERSATION)
                .where(IM_USER_CONVERSATION.OWNER_USER_ID.eq(ownerUserId))
                .orderBy(IM_USER_CONVERSATION.UPDATED_AT.desc())
                .limit(MAX_FIND_ALL_LIMIT)
                .fetch(JdbcUserConversationRepository::toDomain));
    }

    @Override
    public List<UserConversation> findByIds(String ownerUserId, List<String> conversationIds) {
        List<String> validIds = JdbcSqlSupport.distinctNonBlank(conversationIds);
        if (JdbcSqlSupport.isBlank(ownerUserId) || validIds.isEmpty()) {
            return new ArrayList<>();
        }
        List<UserConversation> results = new ArrayList<>(validIds.size());
        for (List<String> chunk : JdbcSqlSupport.chunked(validIds)) {
            results.addAll(dsl.selectFrom(IM_USER_CONVERSATION)
                    .where(IM_USER_CONVERSATION.OWNER_USER_ID.eq(ownerUserId))
                    .and(IM_USER_CONVERSATION.CONVERSATION_ID.in(chunk))
                    .fetch(JdbcUserConversationRepository::toDomain));
        }
        return results;
    }

    @Override
    public List<String> findConversationIds(String ownerUserId) {
        if (JdbcSqlSupport.isBlank(ownerUserId)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(dsl.select(IM_USER_CONVERSATION.CONVERSATION_ID)
                .from(IM_USER_CONVERSATION)
                .where(IM_USER_CONVERSATION.OWNER_USER_ID.eq(ownerUserId))
                .orderBy(IM_USER_CONVERSATION.UPDATED_AT.desc())
                .limit(MAX_FIND_ALL_LIMIT)
                .fetch(IM_USER_CONVERSATION.CONVERSATION_ID));
    }

    @Override
    public List<String> findExistingOwnerUserIds(List<String> ownerUserIds, String conversationId) {
        List<String> validOwners = JdbcSqlSupport.distinctNonBlank(ownerUserIds);
        if (validOwners.isEmpty() || JdbcSqlSupport.isBlank(conversationId)) {
            return new ArrayList<>();
        }
        List<String> results = new ArrayList<>(validOwners.size());
        for (List<String> chunk : JdbcSqlSupport.chunked(validOwners)) {
            results.addAll(dsl.select(IM_USER_CONVERSATION.OWNER_USER_ID)
                    .from(IM_USER_CONVERSATION)
                    .where(IM_USER_CONVERSATION.CONVERSATION_ID.eq(conversationId))
                    .and(IM_USER_CONVERSATION.OWNER_USER_ID.in(chunk))
                    .fetch(IM_USER_CONVERSATION.OWNER_USER_ID));
        }
        return results;
    }

    @Override
    public List<String> findNotNotifyConversationIds(String ownerUserId) {
        if (JdbcSqlSupport.isBlank(ownerUserId)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(dsl.select(IM_USER_CONVERSATION.CONVERSATION_ID)
                .from(IM_USER_CONVERSATION)
                .where(IM_USER_CONVERSATION.OWNER_USER_ID.eq(ownerUserId))
                .and(IM_USER_CONVERSATION.RECEIVE_OPT.eq(ReceiveOption.DO_NOT_DISTURB.getCode()))
                .orderBy(IM_USER_CONVERSATION.UPDATED_AT.desc())
                .fetch(IM_USER_CONVERSATION.CONVERSATION_ID));
    }

    @Override
    public List<String> findPinnedConversationIds(String ownerUserId) {
        if (JdbcSqlSupport.isBlank(ownerUserId)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(dsl.select(IM_USER_CONVERSATION.CONVERSATION_ID)
                .from(IM_USER_CONVERSATION)
                .where(IM_USER_CONVERSATION.OWNER_USER_ID.eq(ownerUserId))
                .and(IM_USER_CONVERSATION.PINNED.isTrue())
                .orderBy(IM_USER_CONVERSATION.UPDATED_AT.desc())
                .fetch(IM_USER_CONVERSATION.CONVERSATION_ID));
    }

    private static UserConversation toDomain(ImUserConversationRecord rec) {
        UserConversation conversation = new UserConversation();
        conversation.setOwnerUserId(rec.getOwnerUserId());
        conversation.setConversationId(rec.getConversationId());
        conversation.setChatType(JooqSupport.intOrZero(rec.getConversationType()));
        conversation.setTargetId(rec.getTargetId());
        conversation.setReceiveOpt(JooqSupport.intOrZero(rec.getReceiveOpt()));
        conversation.setUnreadCount(JooqSupport.intOrZero(rec.getUnreadCount()));
        conversation.setPinned(JooqSupport.boolOrFalse(rec.getPinned()));
        conversation.setAttachedInfo(rec.getAttachedInfo());
        conversation.setGroupAtType(JooqSupport.intOrZero(rec.getGroupAtType()));
        conversation.setAutoCleanup(JooqSupport.boolOrFalse(rec.getAutoCleanup()));
        conversation.setCleanupCycle(JooqSupport.longOrZero(rec.getAutoCleanupCycle()));
        conversation.setLatestCleanupTime(JooqSupport.longOrZero(rec.getLatestCleanupTime()));
        conversation.setCreatedAt(JooqSupport.longOrZero(rec.getCreatedAt()));
        conversation.setUpdatedAt(JooqSupport.longOrZero(rec.getUpdatedAt()));
        return conversation;
    }

    private static long effectiveTimestamp(long createdAt, long updatedAt) {
        if (updatedAt > 0L) {
            return updatedAt;
        }
        return createdAt > 0L ? createdAt : System.currentTimeMillis();
    }
}
