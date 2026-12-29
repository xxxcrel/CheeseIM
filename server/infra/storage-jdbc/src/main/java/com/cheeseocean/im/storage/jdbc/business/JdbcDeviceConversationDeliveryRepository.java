package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.core.business.repository.DeviceConversationDeliveryRepository;
import org.jooq.BatchBindStep;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Query;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_DEVICE_CONVERSATION_DELIVERY;

/**
 * {@link DeviceConversationDeliveryRepository} 的 jOOQ 关系型共享实现。
 *
 * <p>基于单语句 {@code GREATEST} 参数化批量 upsert 分块提交设备送达水位，消除 3 步写放大与 InnoDB 间隙锁死锁。</p>
 *
 * @author xxxcrel
 */
public class JdbcDeviceConversationDeliveryRepository implements DeviceConversationDeliveryRepository {

    private final DSLContext dsl;
    private final TransactionTemplate transactionTemplate;
    private final Query upsertDeliveredSeqTemplate;

    public JdbcDeviceConversationDeliveryRepository(DSLContext dsl, TransactionTemplate transactionTemplate) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
        var conflictStep = dsl.insertInto(
                        IM_DEVICE_CONVERSATION_DELIVERY,
                        IM_DEVICE_CONVERSATION_DELIVERY.USER_ID,
                        IM_DEVICE_CONVERSATION_DELIVERY.DEVICE_ID,
                        IM_DEVICE_CONVERSATION_DELIVERY.CONVERSATION_ID,
                        IM_DEVICE_CONVERSATION_DELIVERY.DELIVERED_SEQ)
                .values((String) null, null, null, null)
                .onConflict(
                        IM_DEVICE_CONVERSATION_DELIVERY.USER_ID,
                        IM_DEVICE_CONVERSATION_DELIVERY.DEVICE_ID,
                        IM_DEVICE_CONVERSATION_DELIVERY.CONVERSATION_ID)
                .doUpdate()
                .set(
                        IM_DEVICE_CONVERSATION_DELIVERY.DELIVERED_SEQ,
                        DSL.greatest(
                                IM_DEVICE_CONVERSATION_DELIVERY.DELIVERED_SEQ,
                                DSL.excluded(IM_DEVICE_CONVERSATION_DELIVERY.DELIVERED_SEQ)));
        this.upsertDeliveredSeqTemplate = dsl.family() == SQLDialect.POSTGRES
                ? conflictStep.where(IM_DEVICE_CONVERSATION_DELIVERY.DELIVERED_SEQ.lt(
                        DSL.excluded(IM_DEVICE_CONVERSATION_DELIVERY.DELIVERED_SEQ)))
                : conflictStep;
    }

    @Override
    public void updateDeliveredSeq(String userId, String deviceId, String conversationId, long deliveredSeq) {
        updateDeliveredSeqBatch(List.of(new DeliveredSeqUpdate(userId, deviceId, conversationId, deliveredSeq)));
    }

    @Override
    public long findDeliveredSeq(String userId, String deviceId, String conversationId) {
        return dsl.select(IM_DEVICE_CONVERSATION_DELIVERY.DELIVERED_SEQ)
                .from(IM_DEVICE_CONVERSATION_DELIVERY)
                .where(IM_DEVICE_CONVERSATION_DELIVERY.USER_ID.eq(userId)
                        .and(IM_DEVICE_CONVERSATION_DELIVERY.DEVICE_ID.eq(deviceId))
                        .and(IM_DEVICE_CONVERSATION_DELIVERY.CONVERSATION_ID.eq(conversationId)))
                .fetchOptional(IM_DEVICE_CONVERSATION_DELIVERY.DELIVERED_SEQ)
                .orElse(0L);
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
                    transactionTemplate.executeWithoutResult(status -> {
                        BatchBindStep batch = dsl.batch(upsertDeliveredSeqTemplate);
                        for (DeliveredSeqUpdate item : chunk) {
                            batch.bind(item.userId(), item.deviceId(), item.conversationId(), item.deliveredSeq());
                        }
                        batch.execute();
                    }));
        }
    }

    @Override
    public Map<String, Long> findMaxDeliveredSeqByUserConversations(List<UserConversationQuery> queries) {
        if (queries == null || queries.isEmpty()) {
            return Map.of();
        }
        Set<UserConversationQuery> unique = new LinkedHashSet<>(queries.size());
        for (UserConversationQuery query : queries) {
            if (query != null
                    && !JdbcSqlSupport.isBlank(query.userId())
                    && !JdbcSqlSupport.isBlank(query.conversationId())) {
                unique.add(query);
            }
        }
        if (unique.isEmpty()) {
            return Map.of();
        }
        Field<Long> maxDeliveredField = DSL.max(IM_DEVICE_CONVERSATION_DELIVERY.DELIVERED_SEQ);
        Map<String, Long> result = new LinkedHashMap<>(unique.size());
        for (List<UserConversationQuery> chunk :
                JdbcSqlSupport.chunked(unique, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
            List<Condition> conditions = new ArrayList<>(chunk.size());
            for (UserConversationQuery query : chunk) {
                conditions.add(IM_DEVICE_CONVERSATION_DELIVERY.USER_ID.eq(query.userId())
                        .and(IM_DEVICE_CONVERSATION_DELIVERY.CONVERSATION_ID.eq(query.conversationId())));
            }
            dsl.select(
                            IM_DEVICE_CONVERSATION_DELIVERY.CONVERSATION_ID,
                            maxDeliveredField)
                    .from(IM_DEVICE_CONVERSATION_DELIVERY)
                    .where(DSL.or(conditions))
                    .groupBy(IM_DEVICE_CONVERSATION_DELIVERY.CONVERSATION_ID)
                    .fetch()
                    .forEach(record -> {
                        String conversationId = record.get(IM_DEVICE_CONVERSATION_DELIVERY.CONVERSATION_ID);
                        Long maxSeq = record.get(maxDeliveredField);
                        if (conversationId != null && maxSeq != null) {
                            result.merge(conversationId, maxSeq, Math::max);
                        }
                    });
        }
        return result;
    }

    private record DeliveryKey(String userId, String deviceId, String conversationId) {
    }
}
