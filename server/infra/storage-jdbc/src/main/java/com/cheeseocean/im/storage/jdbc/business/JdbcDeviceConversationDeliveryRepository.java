package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.core.business.repository.DeviceConversationDeliveryRepository;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * {@link DeviceConversationDeliveryRepository} 的关系型共享 JDBC 实现，单调推进设备送达水位。
 *
 * @author xxxcrel
 */
public class JdbcDeviceConversationDeliveryRepository implements DeviceConversationDeliveryRepository {

    private static final String UPDATE_MAX_SQL = """
            UPDATE im_device_conversation_delivery
            SET delivered_seq = CASE WHEN delivered_seq < ? THEN ? ELSE delivered_seq END
            WHERE user_id = ? AND device_id = ? AND conversation_id = ?
            """;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final SqlDialect dialect;

    public JdbcDeviceConversationDeliveryRepository(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
        this.dialect = Objects.requireNonNull(dialect, "dialect");
    }

    @Override
    public void updateDeliveredSeq(String userId, String deviceId, String conversationId, long deliveredSeq) {
        updateDeliveredSeqBatch(List.of(new DeliveredSeqUpdate(userId, deviceId, conversationId, deliveredSeq)));
    }

    @Override
    public void updateDeliveredSeqBatch(List<DeliveredSeqUpdate> updates) {
        if (updates == null || updates.isEmpty()) {
            return;
        }
        Map<DeliveryKey, Long> compacted = new LinkedHashMap<>();
        for (DeliveredSeqUpdate update : updates) {
            if (update == null
                    || JdbcSqlSupport.isBlank(update.userId())
                    || JdbcSqlSupport.isBlank(update.deviceId())
                    || JdbcSqlSupport.isBlank(update.conversationId())) {
                continue;
            }
            compacted.merge(
                    new DeliveryKey(update.userId(), update.deviceId(), update.conversationId()),
                    update.deliveredSeq(),
                    Math::max);
        }
        if (compacted.isEmpty()) {
            return;
        }
        List<DeliveredSeqUpdate> sorted = new ArrayList<>(compacted.size());
        for (Map.Entry<DeliveryKey, Long> entry : compacted.entrySet()) {
            DeliveryKey key = entry.getKey();
            sorted.add(new DeliveredSeqUpdate(key.userId(), key.deviceId(), key.conversationId(), entry.getValue()));
        }
        sorted.sort(Comparator.comparing(DeliveredSeqUpdate::userId)
                .thenComparing(DeliveredSeqUpdate::deviceId)
                .thenComparing(DeliveredSeqUpdate::conversationId));

        transactionTemplate.executeWithoutResult(status -> {
            int[] updated = executeMonotonicUpdate(sorted);
            List<DeliveredSeqUpdate> missing = JdbcSqlSupport.filterNotInserted(sorted, updated);
            if (missing.isEmpty()) {
                return;
            }
            int[] inserted = jdbcTemplate.batchUpdate(
                    dialect.insertDeviceDeliveryIgnoreSql(),
                    new BatchPreparedStatementSetter() {
                        @Override
                        public void setValues(PreparedStatement ps, int i) throws SQLException {
                            DeliveredSeqUpdate item = missing.get(i);
                            ps.setString(1, item.userId());
                            ps.setString(2, item.deviceId());
                            ps.setString(3, item.conversationId());
                            ps.setLong(4, item.deliveredSeq());
                        }

                        @Override
                        public int getBatchSize() {
                            return missing.size();
                        }
                    });
            List<DeliveredSeqUpdate> raced = JdbcSqlSupport.filterNotInserted(missing, inserted);
            if (!raced.isEmpty()) {
                executeMonotonicUpdate(raced);
            }
        });
    }

    private int[] executeMonotonicUpdate(List<DeliveredSeqUpdate> entries) {
        return jdbcTemplate.batchUpdate(UPDATE_MAX_SQL, new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                DeliveredSeqUpdate item = entries.get(i);
                ps.setLong(1, item.deliveredSeq());
                ps.setLong(2, item.deliveredSeq());
                ps.setString(3, item.userId());
                ps.setString(4, item.deviceId());
                ps.setString(5, item.conversationId());
            }

            @Override
            public int getBatchSize() {
                return entries.size();
            }
        });
    }

    private record DeliveryKey(String userId, String deviceId, String conversationId) {
    }
}
