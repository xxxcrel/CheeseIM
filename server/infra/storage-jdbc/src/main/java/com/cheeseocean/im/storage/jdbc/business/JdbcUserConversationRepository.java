package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import com.cheeseocean.im.storage.jdbc.table.Column;
import com.cheeseocean.im.storage.jdbc.table.TableSpec;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * {@link UserConversationRepository} 的关系型共享 JDBC 实现。
 *
 * @author xxxcrel
 */
public class JdbcUserConversationRepository implements UserConversationRepository {

    private static final Column<ConversationRow, String> COL_OWNER_USER_ID =
            Column.string("owner_user_id", ConversationRow::ownerUserId);
    private static final Column<ConversationRow, String> COL_CONVERSATION_ID =
            Column.string("conversation_id", ConversationRow::conversationId);
    private static final Column<ConversationRow, Integer> COL_CONVERSATION_TYPE =
            Column.int32("conversation_type", ConversationRow::conversationType);
    private static final Column<ConversationRow, String> COL_TARGET_ID =
            Column.string("target_id", ConversationRow::targetId);
    private static final Column<ConversationRow, Integer> COL_RECEIVE_OPT =
            Column.int32("receive_opt", ConversationRow::receiveOpt);
    private static final Column<ConversationRow, Integer> COL_UNREAD_COUNT =
            Column.int32("unread_count", ConversationRow::unreadCount);
    private static final Column<ConversationRow, Boolean> COL_PINNED =
            Column.bool("pinned", ConversationRow::pinned);
    private static final Column<ConversationRow, String> COL_ATTACHED_INFO =
            Column.string("attached_info", ConversationRow::attachedInfo);
    private static final Column<ConversationRow, Integer> COL_GROUP_AT_TYPE =
            Column.int32("group_at_type", ConversationRow::groupAtType);
    private static final Column<ConversationRow, Boolean> COL_AUTO_CLEANUP =
            Column.bool("auto_cleanup", ConversationRow::autoCleanup);
    private static final Column<ConversationRow, Long> COL_AUTO_CLEANUP_CYCLE =
            Column.int64("auto_cleanup_cycle", ConversationRow::autoCleanupCycle);
    private static final Column<ConversationRow, Long> COL_LATEST_CLEANUP_TIME =
            Column.int64("latest_cleanup_time", ConversationRow::latestCleanupTime);
    private static final Column<ConversationRow, Long> COL_CREATED_AT =
            Column.int64("created_at", ConversationRow::createdAt);
    private static final Column<ConversationRow, Long> COL_UPDATED_AT =
            Column.int64("updated_at", ConversationRow::updatedAt);

    private static final TableSpec<ConversationRow> TABLE =
            TableSpec.<ConversationRow>builder("im_user_conversation")
                    .pk(COL_OWNER_USER_ID)
                    .pk(COL_CONVERSATION_ID)
                    .column(COL_CONVERSATION_TYPE)
                    .column(COL_TARGET_ID)
                    .column(COL_RECEIVE_OPT)
                    .column(COL_UNREAD_COUNT)
                    .column(COL_PINNED)
                    .column(COL_ATTACHED_INFO)
                    .column(COL_GROUP_AT_TYPE)
                    .column(COL_AUTO_CLEANUP)
                    .column(COL_AUTO_CLEANUP_CYCLE)
                    .column(COL_LATEST_CLEANUP_TIME)
                    .column(COL_CREATED_AT)
                    .column(COL_UPDATED_AT)
                    .build();

    private static final Map<String, String> ALLOWED_COLUMNS = Map.ofEntries(
            Map.entry("conversationType", COL_CONVERSATION_TYPE.name()),
            Map.entry("chatType", COL_CONVERSATION_TYPE.name()),
            Map.entry("targetId", COL_TARGET_ID.name()),
            Map.entry("receiveOpt", COL_RECEIVE_OPT.name()),
            Map.entry("unreadCount", COL_UNREAD_COUNT.name()),
            Map.entry("pinned", COL_PINNED.name()),
            Map.entry("attachedInfo", COL_ATTACHED_INFO.name()),
            Map.entry("groupAtType", COL_GROUP_AT_TYPE.name()),
            Map.entry("autoCleanup", COL_AUTO_CLEANUP.name()),
            Map.entry("autoCleanupCycle", COL_AUTO_CLEANUP_CYCLE.name()),
            Map.entry("cleanupCycle", COL_AUTO_CLEANUP_CYCLE.name()),
            Map.entry("latestCleanupTime", COL_LATEST_CLEANUP_TIME.name()),
            Map.entry("createdAt", COL_CREATED_AT.name()),
            Map.entry("updatedAt", COL_UPDATED_AT.name())
    );

    private final JdbcTemplate jdbcTemplate;
    private final String insertIgnoreSql;
    private final String upsertSql;

    public JdbcUserConversationRepository(JdbcTemplate jdbcTemplate, SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        Objects.requireNonNull(dialect, "dialect");
        this.insertIgnoreSql = dialect.insertIgnore(TABLE);
        this.upsertSql = dialect.upsert(
                TABLE,
                List.of(COL_CONVERSATION_TYPE, COL_TARGET_ID, COL_RECEIVE_OPT, COL_UNREAD_COUNT, COL_PINNED,
                        COL_ATTACHED_INFO, COL_GROUP_AT_TYPE, COL_AUTO_CLEANUP, COL_AUTO_CLEANUP_CYCLE,
                        COL_LATEST_CLEANUP_TIME, COL_UPDATED_AT));
    }

    @Override
    public void createIfAbsent(UserConversation conversation) {
        if (conversation == null
                || JdbcSqlSupport.isBlank(conversation.getOwnerUserId())
                || JdbcSqlSupport.isBlank(conversation.getConversationId())) {
            return;
        }
        long now = effectiveTimestamp(conversation.getCreatedAt(), conversation.getUpdatedAt());
        jdbcTemplate.update(insertIgnoreSql, TABLE.setter(toRow(conversation, now)));
    }

    @Override
    public void saveAll(List<UserConversation> conversations) {
        if (conversations == null || conversations.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        List<ConversationRow> valid = new ArrayList<>(conversations.stream()
                .filter(c -> c != null
                        && !JdbcSqlSupport.isBlank(c.getOwnerUserId())
                        && !JdbcSqlSupport.isBlank(c.getConversationId()))
                .map(c -> toRow(c, now))
                .toList());
        if (valid.isEmpty()) {
            return;
        }
        valid.sort(Comparator.comparing(ConversationRow::ownerUserId)
                .thenComparing(ConversationRow::conversationId));
        for (List<ConversationRow> chunk : JdbcSqlSupport.chunked(valid, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
            jdbcTemplate.batchUpdate(upsertSql, TABLE.batchSetter(chunk));
        }
    }

    @Override
    public void updateFields(String ownerUserId, String conversationId, Map<String, Object> fields) {
        if (JdbcSqlSupport.isBlank(ownerUserId) || JdbcSqlSupport.isBlank(conversationId)
                || fields == null || fields.isEmpty()) {
            return;
        }
        JdbcSqlSupport.DynamicSetClause validated = JdbcSqlSupport.buildDynamicSet(fields, ALLOWED_COLUMNS);
        if (validated.sql().isEmpty()) {
            return;
        }
        Map<String, Object> merged = new LinkedHashMap<>(fields);
        merged.put("updatedAt", System.currentTimeMillis());
        JdbcSqlSupport.DynamicSetClause setClause = JdbcSqlSupport.buildDynamicSet(merged, ALLOWED_COLUMNS);
        List<Object> params = new ArrayList<>(setClause.params());
        params.add(ownerUserId);
        params.add(conversationId);
        jdbcTemplate.update(
                "UPDATE im_user_conversation SET " + setClause.sql()
                        + " WHERE owner_user_id = ? AND conversation_id = ?",
                params.toArray());
    }

    @Override
    public void updateBatchFields(List<String> ownerUserIds, String conversationId, Map<String, Object> fields) {
        List<String> validOwners = JdbcSqlSupport.distinctNonBlank(ownerUserIds);
        if (validOwners.isEmpty() || JdbcSqlSupport.isBlank(conversationId) || fields == null || fields.isEmpty()) {
            return;
        }
        JdbcSqlSupport.DynamicSetClause validated = JdbcSqlSupport.buildDynamicSet(fields, ALLOWED_COLUMNS);
        if (validated.sql().isEmpty()) {
            return;
        }
        validOwners.sort(String::compareTo);
        Map<String, Object> merged = new LinkedHashMap<>(fields);
        merged.put("updatedAt", System.currentTimeMillis());
        JdbcSqlSupport.DynamicSetClause setClause = JdbcSqlSupport.buildDynamicSet(merged, ALLOWED_COLUMNS);
        for (List<String> chunk : JdbcSqlSupport.chunked(validOwners)) {
            String sql = "UPDATE im_user_conversation SET " + setClause.sql()
                    + " WHERE conversation_id = ? AND owner_user_id IN ("
                    + JdbcSqlSupport.placeholders(chunk.size()) + ")";
            List<Object> params = new ArrayList<>(setClause.params().size() + chunk.size() + 1);
            params.addAll(setClause.params());
            params.add(conversationId);
            params.addAll(chunk);
            jdbcTemplate.update(sql, params.toArray());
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
            jdbcTemplate.batchUpdate(
                    "UPDATE im_user_conversation SET unread_count = 0, updated_at = ? WHERE owner_user_id = ? AND conversation_id = ?",
                    new BatchPreparedStatementSetter() {
                        @Override
                        public void setValues(PreparedStatement ps, int i) throws SQLException {
                            ConversationKey key = chunk.get(i);
                            ps.setLong(1, now);
                            ps.setString(2, key.ownerUserId());
                            ps.setString(3, key.conversationId());
                        }

                        @Override
                        public int getBatchSize() {
                            return chunk.size();
                        }
                    });
        }
    }

    @Override
    public void delete(String ownerUserId, String conversationId) {
        if (JdbcSqlSupport.isBlank(ownerUserId) || JdbcSqlSupport.isBlank(conversationId)) {
            return;
        }
        jdbcTemplate.update(TABLE.deleteByPkSql(), ownerUserId, conversationId);
    }

    @Override
    public UserConversation findOne(String ownerUserId, String conversationId) {
        if (JdbcSqlSupport.isBlank(ownerUserId) || JdbcSqlSupport.isBlank(conversationId)) {
            return null;
        }
        List<UserConversation> rows = jdbcTemplate.query(
                TABLE.selectByPkSql(),
                JdbcUserConversationRepository::mapRow,
                ownerUserId,
                conversationId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Override
    public List<UserConversation> findAll(String ownerUserId) {
        if (JdbcSqlSupport.isBlank(ownerUserId)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(jdbcTemplate.query(
                TABLE.selectFromSql() + "WHERE owner_user_id = ? ORDER BY updated_at DESC",
                JdbcUserConversationRepository::mapRow,
                ownerUserId));
    }

    @Override
    public List<UserConversation> findByIds(String ownerUserId, List<String> conversationIds) {
        List<String> validIds = JdbcSqlSupport.distinctNonBlank(conversationIds);
        if (JdbcSqlSupport.isBlank(ownerUserId) || validIds.isEmpty()) {
            return new ArrayList<>();
        }
        List<UserConversation> results = new ArrayList<>(validIds.size());
        for (List<String> chunk : JdbcSqlSupport.chunked(validIds)) {
            String sql = TABLE.selectFromSql() + "WHERE owner_user_id = ? AND conversation_id IN ("
                    + JdbcSqlSupport.placeholders(chunk.size()) + ")";
            List<Object> params = new ArrayList<>(chunk.size() + 1);
            params.add(ownerUserId);
            params.addAll(chunk);
            results.addAll(jdbcTemplate.query(sql, JdbcUserConversationRepository::mapRow, params.toArray()));
        }
        return results;
    }

    @Override
    public List<String> findConversationIds(String ownerUserId) {
        if (JdbcSqlSupport.isBlank(ownerUserId)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(jdbcTemplate.query(
                "SELECT conversation_id FROM im_user_conversation WHERE owner_user_id = ?",
                (rs, rowNum) -> rs.getString(1),
                ownerUserId));
    }

    @Override
    public List<String> findExistingOwnerUserIds(List<String> ownerUserIds, String conversationId) {
        List<String> validOwners = JdbcSqlSupport.distinctNonBlank(ownerUserIds);
        if (validOwners.isEmpty() || JdbcSqlSupport.isBlank(conversationId)) {
            return new ArrayList<>();
        }
        List<String> results = new ArrayList<>(validOwners.size());
        for (List<String> chunk : JdbcSqlSupport.chunked(validOwners)) {
            String sql = "SELECT owner_user_id FROM im_user_conversation WHERE conversation_id = ? AND owner_user_id IN ("
                    + JdbcSqlSupport.placeholders(chunk.size()) + ")";
            List<Object> params = new ArrayList<>(chunk.size() + 1);
            params.add(conversationId);
            params.addAll(chunk);
            results.addAll(jdbcTemplate.query(sql, (rs, rowNum) -> rs.getString(1), params.toArray()));
        }
        return results;
    }

    @Override
    public List<String> findNotNotifyConversationIds(String ownerUserId) {
        if (JdbcSqlSupport.isBlank(ownerUserId)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(jdbcTemplate.query(
                "SELECT conversation_id FROM im_user_conversation WHERE owner_user_id = ? AND receive_opt = ? ORDER BY updated_at DESC",
                (rs, rowNum) -> rs.getString(1),
                ownerUserId,
                ReceiveOption.DO_NOT_DISTURB.getCode()));
    }

    @Override
    public List<String> findPinnedConversationIds(String ownerUserId) {
        if (JdbcSqlSupport.isBlank(ownerUserId)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(jdbcTemplate.query(
                "SELECT conversation_id FROM im_user_conversation WHERE owner_user_id = ? AND pinned = TRUE ORDER BY updated_at DESC",
                (rs, rowNum) -> rs.getString(1),
                ownerUserId));
    }

    private static ConversationRow toRow(UserConversation c, long now) {
        return new ConversationRow(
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

    private static UserConversation mapRow(ResultSet rs, int rowNum) throws SQLException {
        UserConversation conversation = new UserConversation();
        conversation.setOwnerUserId(COL_OWNER_USER_ID.read(rs));
        conversation.setConversationId(COL_CONVERSATION_ID.read(rs));
        conversation.setChatType(COL_CONVERSATION_TYPE.read(rs));
        conversation.setTargetId(COL_TARGET_ID.read(rs));
        conversation.setReceiveOpt(COL_RECEIVE_OPT.read(rs));
        conversation.setUnreadCount(COL_UNREAD_COUNT.read(rs));
        conversation.setPinned(Boolean.TRUE.equals(COL_PINNED.read(rs)));
        conversation.setAttachedInfo(COL_ATTACHED_INFO.read(rs));
        conversation.setGroupAtType(COL_GROUP_AT_TYPE.read(rs));
        conversation.setAutoCleanup(Boolean.TRUE.equals(COL_AUTO_CLEANUP.read(rs)));
        conversation.setCleanupCycle(COL_AUTO_CLEANUP_CYCLE.read(rs));
        conversation.setLatestCleanupTime(COL_LATEST_CLEANUP_TIME.read(rs));
        conversation.setCreatedAt(COL_CREATED_AT.read(rs));
        conversation.setUpdatedAt(COL_UPDATED_AT.read(rs));
        return conversation;
    }

    private static long effectiveTimestamp(long createdAt, long updatedAt) {
        if (updatedAt > 0L) {
            return updatedAt;
        }
        return createdAt > 0L ? createdAt : System.currentTimeMillis();
    }

    private record ConversationRow(
            String ownerUserId,
            String conversationId,
            int conversationType,
            String targetId,
            int receiveOpt,
            int unreadCount,
            boolean pinned,
            String attachedInfo,
            int groupAtType,
            boolean autoCleanup,
            long autoCleanupCycle,
            long latestCleanupTime,
            long createdAt,
            long updatedAt) {
    }
}
