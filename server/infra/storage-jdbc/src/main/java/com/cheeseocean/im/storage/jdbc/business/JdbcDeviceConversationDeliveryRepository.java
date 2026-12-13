package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.core.business.repository.DeviceConversationDeliveryRepository;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import com.cheeseocean.im.storage.jdbc.table.Column;
import com.cheeseocean.im.storage.jdbc.table.TableSpec;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * {@link DeviceConversationDeliveryRepository} 的关系型共享 JDBC 实现。
 *
 * <p>基于方言单语句 {@code GREATEST} 原子 upsert 分块批写设备送达水位，消除 3 步写放大与 InnoDB 间隙锁死锁。</p>
 *
 * @author xxxcrel
 */
public class JdbcDeviceConversationDeliveryRepository implements DeviceConversationDeliveryRepository {

    private static final Column<DeliveredSeqUpdate, String> COL_USER_ID =
            Column.string("user_id", DeliveredSeqUpdate::userId);
    private static final Column<DeliveredSeqUpdate, String> COL_DEVICE_ID =
            Column.string("device_id", DeliveredSeqUpdate::deviceId);
    private static final Column<DeliveredSeqUpdate, String> COL_CONVERSATION_ID =
            Column.string("conversation_id", DeliveredSeqUpdate::conversationId);
    private static final Column<DeliveredSeqUpdate, Long> COL_DELIVERED_SEQ =
            Column.int64("delivered_seq", DeliveredSeqUpdate::deliveredSeq);

    private static final TableSpec<DeliveredSeqUpdate> TABLE =
            TableSpec.<DeliveredSeqUpdate>builder("im_device_conversation_delivery")
                    .pk(COL_USER_ID)
                    .pk(COL_DEVICE_ID)
                    .pk(COL_CONVERSATION_ID)
                    .column(COL_DELIVERED_SEQ)
                    .build();

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final String upsertDeliveredSeqSql;

    public JdbcDeviceConversationDeliveryRepository(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
        Objects.requireNonNull(dialect, "dialect");
        this.upsertDeliveredSeqSql = dialect.upsertMonotonicMax(TABLE, COL_DELIVERED_SEQ);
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
            if (update.deliveredSeq() < 0L) {
                throw new IllegalArgumentException("deliveredSeq must not be negative: " + update.deliveredSeq());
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

        for (List<DeliveredSeqUpdate> chunk : JdbcSqlSupport.chunked(sorted, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
            JdbcSqlSupport.executeWithUpsertRetry(() ->
                    transactionTemplate.executeWithoutResult(status ->
                            jdbcTemplate.batchUpdate(upsertDeliveredSeqSql, TABLE.batchSetter(chunk))));
        }
    }

    private record DeliveryKey(String userId, String deviceId, String conversationId) {
    }
}
