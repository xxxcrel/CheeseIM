package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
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

    private static final String SELECT_COLUMNS = """
            SELECT owner_user_id, conversation_id, conversation_type, target_id, receive_opt,
                   unread_count, pinned, attached_info, group_at_type, auto_cleanup,
                   auto_cleanup_cycle, latest_cleanup_time, created_at, updated_at
            FROM im_user_conversation
            """;

    private static final Map<String, String> ALLOWED_COLUMNS = Map.ofEntries(
            Map.entry("conversationType", "conversation_type"),
            Map.entry("chatType", "conversation_type"),
            Map.entry("targetId", "target_id"),
            Map.entry("receiveOpt", "receive_opt"),
            Map.entry("unreadCount", "unread_count"),
            Map.entry("pinned", "pinned"),
            Map.entry("attachedInfo", "attached_info"),
            Map.entry("groupAtType", "group_at_type"),
            Map.entry("autoCleanup", "auto_cleanup"),
            Map.entry("autoCleanupCycle", "auto_cleanup_cycle"),
            Map.entry("cleanupCycle", "auto_cleanup_cycle"),
            Map.entry("latestCleanupTime", "latest_cleanup_time"),
            Map.entry("createdAt", "created_at"),
            Map.entry("updatedAt", "updated_at")
    );

    private final JdbcTemplate jdbcTemplate;
    private final SqlDialect dialect;
    private final RowMapper<UserConversation> rowMapper;

    public JdbcUserConversationRepository(JdbcTemplate jdbcTemplate, SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        this.rowMapper = this::mapRow;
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
        jdbcTemplate.update(
                dialect.insertUserConversationIgnoreSql(),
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

    @Override
    public void saveAll(List<UserConversation> conversations) {
        if (conversations == null || conversations.isEmpty()) {
            return;
        }
        List<UserConversation> valid = conversations.stream()
                .filter(c -> c != null
                        && !JdbcSqlSupport.isBlank(c.getOwnerUserId())
                        && !JdbcSqlSupport.isBlank(c.getConversationId()))
                .toList();
        if (valid.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        int[] counts = jdbcTemplate.batchUpdate(dialect.insertUserConversationIgnoreSql(), new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                UserConversation c = valid.get(i);
                long createdAt = c.getCreatedAt() > 0L ? c.getCreatedAt() : now;
                long updatedAt = c.getUpdatedAt() > 0L ? c.getUpdatedAt() : now;
                ps.setString(1, c.getOwnerUserId());
                ps.setString(2, c.getConversationId());
                ps.setInt(3, c.getChatType());
                ps.setString(4, c.getTargetId());
                ps.setInt(5, c.getReceiveOpt());
                ps.setInt(6, c.getUnreadCount());
                ps.setBoolean(7, c.isPinned());
                ps.setString(8, c.getAttachedInfo());
                ps.setInt(9, c.getGroupAtType());
                ps.setBoolean(10, c.isAutoCleanup());
                ps.setLong(11, c.getCleanupCycle());
                ps.setLong(12, c.getLatestCleanupTime());
                ps.setLong(13, createdAt);
                ps.setLong(14, updatedAt);
            }

            @Override
            public int getBatchSize() {
                return valid.size();
            }
        });
        List<UserConversation> toUpdate = JdbcSqlSupport.filterNotInserted(valid, counts);
        if (!toUpdate.isEmpty()) {
            jdbcTemplate.batchUpdate(
                    """
                    UPDATE im_user_conversation
                    SET conversation_type = ?, target_id = ?, receive_opt = ?, unread_count = ?,
                        pinned = ?, attached_info = ?, group_at_type = ?, auto_cleanup = ?,
                        auto_cleanup_cycle = ?, latest_cleanup_time = ?, updated_at = ?
                    WHERE owner_user_id = ? AND conversation_id = ?
                    """,
                    new BatchPreparedStatementSetter() {
                        @Override
                        public void setValues(PreparedStatement ps, int i) throws SQLException {
                            UserConversation c = toUpdate.get(i);
                            long updatedAt = c.getUpdatedAt() > 0L ? c.getUpdatedAt() : now;
                            ps.setInt(1, c.getChatType());
                            ps.setString(2, c.getTargetId());
                            ps.setInt(3, c.getReceiveOpt());
                            ps.setInt(4, c.getUnreadCount());
                            ps.setBoolean(5, c.isPinned());
                            ps.setString(6, c.getAttachedInfo());
                            ps.setInt(7, c.getGroupAtType());
                            ps.setBoolean(8, c.isAutoCleanup());
                            ps.setLong(9, c.getCleanupCycle());
                            ps.setLong(10, c.getLatestCleanupTime());
                            ps.setLong(11, updatedAt);
                            ps.setString(12, c.getOwnerUserId());
                            ps.setString(13, c.getConversationId());
                        }

                        @Override
                        public int getBatchSize() {
                            return toUpdate.size();
                        }
                    });
        }
    }

    @Override
    public void updateFields(String ownerUserId, String conversationId, Map<String, Object> fields) {
        if (JdbcSqlSupport.isBlank(ownerUserId) || JdbcSqlSupport.isBlank(conversationId)
                || fields == null || fields.isEmpty()) {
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
        List<ConversationKey> valid = keys.stream()
                .filter(k -> k != null
                        && !JdbcSqlSupport.isBlank(k.ownerUserId())
                        && !JdbcSqlSupport.isBlank(k.conversationId()))
                .toList();
        if (valid.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        jdbcTemplate.batchUpdate(
                "UPDATE im_user_conversation SET unread_count = 0, updated_at = ? WHERE owner_user_id = ? AND conversation_id = ?",
                new BatchPreparedStatementSetter() {
                    @Override
                    public void setValues(PreparedStatement ps, int i) throws SQLException {
                        ConversationKey key = valid.get(i);
                        ps.setLong(1, now);
                        ps.setString(2, key.ownerUserId());
                        ps.setString(3, key.conversationId());
                    }

                    @Override
                    public int getBatchSize() {
                        return valid.size();
                    }
                });
    }

    @Override
    public void delete(String ownerUserId, String conversationId) {
        if (JdbcSqlSupport.isBlank(ownerUserId) || JdbcSqlSupport.isBlank(conversationId)) {
            return;
        }
        jdbcTemplate.update(
                "DELETE FROM im_user_conversation WHERE owner_user_id = ? AND conversation_id = ?",
                ownerUserId,
                conversationId);
    }

    @Override
    public UserConversation findOne(String ownerUserId, String conversationId) {
        if (JdbcSqlSupport.isBlank(ownerUserId) || JdbcSqlSupport.isBlank(conversationId)) {
            return null;
        }
        List<UserConversation> rows = jdbcTemplate.query(
                SELECT_COLUMNS + "WHERE owner_user_id = ? AND conversation_id = ?",
                rowMapper,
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
                SELECT_COLUMNS + "WHERE owner_user_id = ? ORDER BY updated_at DESC",
                rowMapper,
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
            String sql = SELECT_COLUMNS + "WHERE owner_user_id = ? AND conversation_id IN ("
                    + JdbcSqlSupport.placeholders(chunk.size()) + ")";
            List<Object> params = new ArrayList<>(chunk.size() + 1);
            params.add(ownerUserId);
            params.addAll(chunk);
            results.addAll(jdbcTemplate.query(sql, rowMapper, params.toArray()));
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

    private UserConversation mapRow(ResultSet rs, int rowNum) throws SQLException {
        UserConversation conversation = new UserConversation();
        conversation.setOwnerUserId(rs.getString("owner_user_id"));
        conversation.setConversationId(rs.getString("conversation_id"));
        conversation.setChatType(rs.getInt("conversation_type"));
        conversation.setTargetId(rs.getString("target_id"));
        conversation.setReceiveOpt(rs.getInt("receive_opt"));
        conversation.setUnreadCount(rs.getInt("unread_count"));
        conversation.setPinned(rs.getBoolean("pinned"));
        conversation.setAttachedInfo(rs.getString("attached_info"));
        conversation.setGroupAtType(rs.getInt("group_at_type"));
        conversation.setAutoCleanup(rs.getBoolean("auto_cleanup"));
        conversation.setCleanupCycle(rs.getLong("auto_cleanup_cycle"));
        conversation.setLatestCleanupTime(rs.getLong("latest_cleanup_time"));
        conversation.setCreatedAt(rs.getLong("created_at"));
        conversation.setUpdatedAt(rs.getLong("updated_at"));
        return conversation;
    }

    private static long effectiveTimestamp(long createdAt, long updatedAt) {
        if (updatedAt > 0L) {
            return updatedAt;
        }
        return createdAt > 0L ? createdAt : System.currentTimeMillis();
    }
}
