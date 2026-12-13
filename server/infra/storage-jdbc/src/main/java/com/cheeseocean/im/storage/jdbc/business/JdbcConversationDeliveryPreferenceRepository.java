package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.core.business.repository.ConversationDeliveryPreferenceRepository;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import com.cheeseocean.im.storage.jdbc.table.Column;
import com.cheeseocean.im.storage.jdbc.table.TableSpec;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * {@link ConversationDeliveryPreferenceRepository} 的关系型共享 JDBC 实现。
 *
 * @author xxxcrel
 */
public class JdbcConversationDeliveryPreferenceRepository implements ConversationDeliveryPreferenceRepository {

    private static final Column<PreferenceRow, String> COL_CONVERSATION_ID =
            Column.string("conversation_id", PreferenceRow::conversationId);
    private static final Column<PreferenceRow, String> COL_OWNER_USER_ID =
            Column.string("owner_user_id", PreferenceRow::ownerUserId);
    private static final Column<PreferenceRow, Integer> COL_RECEIVE_OPTION =
            Column.int32("receive_option", PreferenceRow::receiveOption);
    private static final Column<PreferenceRow, Long> COL_UPDATED_AT =
            Column.int64("updated_at", PreferenceRow::updatedAt);

    private static final TableSpec<PreferenceRow> TABLE =
            TableSpec.<PreferenceRow>builder("im_conversation_delivery_preference")
                    .pk(COL_CONVERSATION_ID)
                    .pk(COL_OWNER_USER_ID)
                    .column(COL_RECEIVE_OPTION)
                    .column(COL_UPDATED_AT)
                    .build();

    private final JdbcTemplate jdbcTemplate;
    private final String upsertSql;

    public JdbcConversationDeliveryPreferenceRepository(JdbcTemplate jdbcTemplate, SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        Objects.requireNonNull(dialect, "dialect");
        this.upsertSql = dialect.upsert(TABLE);
    }

    @Override
    public void setReceiveOptions(List<String> ownerUserIds, String conversationId, int receiveOption) {
        ReceiveOption option = ReceiveOption.fromCode(receiveOption);
        List<String> normalized = JdbcSqlSupport.distinctNonBlank(ownerUserIds);
        if (normalized.isEmpty() || JdbcSqlSupport.isBlank(conversationId)) {
            return;
        }
        normalized.sort(String::compareTo);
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
        List<PreferenceRow> rows = normalized.stream()
                .map(ownerUserId -> new PreferenceRow(conversationId, ownerUserId, receiveOption, now))
                .toList();
        for (List<PreferenceRow> chunk : JdbcSqlSupport.chunked(rows, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
            jdbcTemplate.batchUpdate(upsertSql, TABLE.batchSetter(chunk));
        }
    }

    @Override
    public void remove(String ownerUserId, String conversationId) {
        if (JdbcSqlSupport.isBlank(ownerUserId) || JdbcSqlSupport.isBlank(conversationId)) {
            return;
        }
        jdbcTemplate.update(TABLE.deleteByPkSql(), conversationId, ownerUserId);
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

    private record PreferenceRow(String conversationId, String ownerUserId, int receiveOption, long updatedAt) {
    }
}
