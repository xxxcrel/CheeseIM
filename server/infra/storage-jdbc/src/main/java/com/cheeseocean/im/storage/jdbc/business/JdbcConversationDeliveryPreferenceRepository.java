package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.core.business.repository.ConversationDeliveryPreferenceRepository;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * {@link ConversationDeliveryPreferenceRepository} 的关系型共享 JDBC 实现。
 *
 * @author xxxcrel
 */
public class JdbcConversationDeliveryPreferenceRepository implements ConversationDeliveryPreferenceRepository {

    private final JdbcTemplate jdbcTemplate;
    private final SqlDialect dialect;

    public JdbcConversationDeliveryPreferenceRepository(JdbcTemplate jdbcTemplate, SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.dialect = Objects.requireNonNull(dialect, "dialect");
    }

    @Override
    public void setReceiveOptions(List<String> ownerUserIds, String conversationId, int receiveOption) {
        ReceiveOption option = ReceiveOption.fromCode(receiveOption);
        List<String> normalized = JdbcSqlSupport.distinctNonBlank(ownerUserIds);
        if (normalized.isEmpty() || JdbcSqlSupport.isBlank(conversationId)) {
            return;
        }
        if (option == ReceiveOption.RECEIVE) {
            for (List<String> chunk : JdbcSqlSupport.chunked(normalized)) {
                String sql = "DELETE FROM im_conversation_delivery_preference WHERE conversation_id = ? AND owner_user_id IN ("
                        + JdbcSqlSupport.placeholders(chunk.size()) + ")";
                List<Object> params = new ArrayList<>(chunk.size() + 1);
                params.add(conversationId);
                params.addAll(chunk);
                jdbcTemplate.update(sql, params.toArray());
            }
            return;
        }
        long now = System.currentTimeMillis();
        int[] counts = jdbcTemplate.batchUpdate(dialect.insertDeliveryPreferenceIgnoreSql(), new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                ps.setString(1, conversationId);
                ps.setString(2, normalized.get(i));
                ps.setInt(3, receiveOption);
                ps.setLong(4, now);
            }

            @Override
            public int getBatchSize() {
                return normalized.size();
            }
        });
        List<String> toUpdate = JdbcSqlSupport.filterNotInserted(normalized, counts);
        if (!toUpdate.isEmpty()) {
            jdbcTemplate.batchUpdate(
                    "UPDATE im_conversation_delivery_preference SET receive_option = ?, updated_at = ? WHERE conversation_id = ? AND owner_user_id = ?",
                    new BatchPreparedStatementSetter() {
                        @Override
                        public void setValues(PreparedStatement ps, int i) throws SQLException {
                            ps.setInt(1, receiveOption);
                            ps.setLong(2, now);
                            ps.setString(3, conversationId);
                            ps.setString(4, toUpdate.get(i));
                        }

                        @Override
                        public int getBatchSize() {
                            return toUpdate.size();
                        }
                    });
        }
    }

    @Override
    public void remove(String ownerUserId, String conversationId) {
        if (JdbcSqlSupport.isBlank(ownerUserId) || JdbcSqlSupport.isBlank(conversationId)) {
            return;
        }
        jdbcTemplate.update(
                "DELETE FROM im_conversation_delivery_preference WHERE conversation_id = ? AND owner_user_id = ?",
                conversationId,
                ownerUserId);
    }

    @Override
    public List<String> findBlockedOwnerUserIds(String conversationId) {
        if (JdbcSqlSupport.isBlank(conversationId)) {
            return List.of();
        }
        return jdbcTemplate.query(
                "SELECT owner_user_id FROM im_conversation_delivery_preference WHERE conversation_id = ? AND receive_option = ?",
                (rs, rowNum) -> rs.getString(1),
                conversationId,
                ReceiveOption.BLOCK.getCode());
    }
}
