package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImUserConversationSyncPointRecord;
import org.jooq.BatchBindStep;
import org.jooq.DSLContext;
import org.jooq.Query;
import org.jooq.Row2;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_USER_CONVERSATION_SYNC_POINT;

/**
 * {@link UserConversationSyncPointRepository} 的 jOOQ 关系型共享实现。
 *
 * <p>{@code maxSeq}/{@code readSeq}/{@code deletedSeq}/{@code deliveredSeq} 均采用单语句 {@code GREATEST} 单调 upsert，
 * 互不覆盖其余水位字段。</p>
 *
 * @author xxxcrel
 */
public class JdbcUserConversationSyncPointRepository implements UserConversationSyncPointRepository {

    private final DSLContext dsl;
    private final TransactionTemplate transactionTemplate;
    private final Query upsertReadSeqTemplate;
    private final Query upsertMaxSeqTemplate;
    private final Query upsertDeletedSeqTemplate;
    private final Query upsertDeliveredSeqTemplate;

    public JdbcUserConversationSyncPointRepository(DSLContext dsl, TransactionTemplate transactionTemplate) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
        var readConflict = dsl.insertInto(
                        IM_USER_CONVERSATION_SYNC_POINT,
                        IM_USER_CONVERSATION_SYNC_POINT.USER_ID,
                        IM_USER_CONVERSATION_SYNC_POINT.CONVERSATION_ID,
                        IM_USER_CONVERSATION_SYNC_POINT.READ_SEQ,
                        IM_USER_CONVERSATION_SYNC_POINT.MAX_SEQ,
                        IM_USER_CONVERSATION_SYNC_POINT.MIN_SEQ,
                        IM_USER_CONVERSATION_SYNC_POINT.DELETED_SEQ,
                        IM_USER_CONVERSATION_SYNC_POINT.DELIVERED_SEQ)
                .values((String) null, null, null, null, null, null, null)
                .onConflict(
                        IM_USER_CONVERSATION_SYNC_POINT.USER_ID,
                        IM_USER_CONVERSATION_SYNC_POINT.CONVERSATION_ID)
                .doUpdate()
                .set(
                        IM_USER_CONVERSATION_SYNC_POINT.READ_SEQ,
                        DSL.greatest(
                                IM_USER_CONVERSATION_SYNC_POINT.READ_SEQ,
                                DSL.excluded(IM_USER_CONVERSATION_SYNC_POINT.READ_SEQ)));
        this.upsertReadSeqTemplate = dsl.family() == SQLDialect.POSTGRES
                ? readConflict.where(IM_USER_CONVERSATION_SYNC_POINT.READ_SEQ.lt(
                        DSL.excluded(IM_USER_CONVERSATION_SYNC_POINT.READ_SEQ)))
                : readConflict;
        var maxConflict = dsl.insertInto(
                        IM_USER_CONVERSATION_SYNC_POINT,
                        IM_USER_CONVERSATION_SYNC_POINT.USER_ID,
                        IM_USER_CONVERSATION_SYNC_POINT.CONVERSATION_ID,
                        IM_USER_CONVERSATION_SYNC_POINT.READ_SEQ,
                        IM_USER_CONVERSATION_SYNC_POINT.MAX_SEQ,
                        IM_USER_CONVERSATION_SYNC_POINT.MIN_SEQ,
                        IM_USER_CONVERSATION_SYNC_POINT.DELETED_SEQ,
                        IM_USER_CONVERSATION_SYNC_POINT.DELIVERED_SEQ)
                .values((String) null, null, null, null, null, null, null)
                .onConflict(
                        IM_USER_CONVERSATION_SYNC_POINT.USER_ID,
                        IM_USER_CONVERSATION_SYNC_POINT.CONVERSATION_ID)
                .doUpdate()
                .set(
                        IM_USER_CONVERSATION_SYNC_POINT.MAX_SEQ,
                        DSL.greatest(
                                IM_USER_CONVERSATION_SYNC_POINT.MAX_SEQ,
                                DSL.excluded(IM_USER_CONVERSATION_SYNC_POINT.MAX_SEQ)));
        this.upsertMaxSeqTemplate = dsl.family() == SQLDialect.POSTGRES
                ? maxConflict.where(IM_USER_CONVERSATION_SYNC_POINT.MAX_SEQ.lt(
                        DSL.excluded(IM_USER_CONVERSATION_SYNC_POINT.MAX_SEQ)))
                : maxConflict;
        // deleted_seq 不加 WHERE 过滤，保证 PostgreSQL/MySQL 在重复或零水位删除时同样获取行排他锁。
        this.upsertDeletedSeqTemplate = dsl.insertInto(
                        IM_USER_CONVERSATION_SYNC_POINT,
                        IM_USER_CONVERSATION_SYNC_POINT.USER_ID,
                        IM_USER_CONVERSATION_SYNC_POINT.CONVERSATION_ID,
                        IM_USER_CONVERSATION_SYNC_POINT.READ_SEQ,
                        IM_USER_CONVERSATION_SYNC_POINT.MAX_SEQ,
                        IM_USER_CONVERSATION_SYNC_POINT.MIN_SEQ,
                        IM_USER_CONVERSATION_SYNC_POINT.DELETED_SEQ,
                        IM_USER_CONVERSATION_SYNC_POINT.DELIVERED_SEQ)
                .values((String) null, null, null, null, null, null, null)
                .onConflict(
                        IM_USER_CONVERSATION_SYNC_POINT.USER_ID,
                        IM_USER_CONVERSATION_SYNC_POINT.CONVERSATION_ID)
                .doUpdate()
                .set(
                        IM_USER_CONVERSATION_SYNC_POINT.DELETED_SEQ,
                        DSL.greatest(
                                IM_USER_CONVERSATION_SYNC_POINT.DELETED_SEQ,
                                DSL.excluded(IM_USER_CONVERSATION_SYNC_POINT.DELETED_SEQ)));
        var deliveredConflict = dsl.insertInto(
                        IM_USER_CONVERSATION_SYNC_POINT,
                        IM_USER_CONVERSATION_SYNC_POINT.USER_ID,
                        IM_USER_CONVERSATION_SYNC_POINT.CONVERSATION_ID,
                        IM_USER_CONVERSATION_SYNC_POINT.READ_SEQ,
                        IM_USER_CONVERSATION_SYNC_POINT.MAX_SEQ,
                        IM_USER_CONVERSATION_SYNC_POINT.MIN_SEQ,
                        IM_USER_CONVERSATION_SYNC_POINT.DELETED_SEQ,
                        IM_USER_CONVERSATION_SYNC_POINT.DELIVERED_SEQ)
                .values((String) null, null, null, null, null, null, null)
                .onConflict(
                        IM_USER_CONVERSATION_SYNC_POINT.USER_ID,
                        IM_USER_CONVERSATION_SYNC_POINT.CONVERSATION_ID)
                .doUpdate()
                .set(
                        IM_USER_CONVERSATION_SYNC_POINT.DELIVERED_SEQ,
                        DSL.greatest(
                                IM_USER_CONVERSATION_SYNC_POINT.DELIVERED_SEQ,
                                DSL.excluded(IM_USER_CONVERSATION_SYNC_POINT.DELIVERED_SEQ)));
        this.upsertDeliveredSeqTemplate = dsl.family() == SQLDialect.POSTGRES
                ? deliveredConflict.where(IM_USER_CONVERSATION_SYNC_POINT.DELIVERED_SEQ.lt(
                        DSL.excluded(IM_USER_CONVERSATION_SYNC_POINT.DELIVERED_SEQ)))
                : deliveredConflict;
    }

    @Override
    public void updateReadSeq(String userId, String conversationId, long readSeq) {
        updateReadSeqBatch(List.of(new ReadSeqUpdate(userId, conversationId, readSeq)));
    }

    @Override
    public void updateReadSeqBatch(List<ReadSeqUpdate> updates) {
        if (updates == null || updates.isEmpty()) {
            return;
        }
        Map<SyncKey, Long> compacted = new LinkedHashMap<>();
        for (ReadSeqUpdate update : updates) {
            if (update == null || JdbcSqlSupport.isBlank(update.userId())
                    || JdbcSqlSupport.isBlank(update.conversationId())) {
                continue;
            }
            if (update.readSeq() < 0L) {
                throw new IllegalArgumentException("readSeq must not be negative: " + update.readSeq());
            }
            compacted.merge(new SyncKey(update.userId(), update.conversationId()), update.readSeq(), Math::max);
        }
        if (compacted.isEmpty()) {
            return;
        }
        executeChunkedMonotonicUpsert(upsertReadSeqTemplate, sortedEntries(compacted), SeqColumn.READ);
    }

    @Override
    public long getDeliveredSeq(String userId, String conversationId) {
        return find(userId, conversationId).map(UserConversationSyncPoint::getDeliveredSeq).orElse(0L);
    }

    @Override
    public void updateDeliveredSeqBatch(List<DeliveredSeqUpdate> updates) {
        if (updates == null || updates.isEmpty()) {
            return;
        }
        Map<SyncKey, Long> compacted = new LinkedHashMap<>();
        for (DeliveredSeqUpdate update : updates) {
            if (update == null || JdbcSqlSupport.isBlank(update.userId())
                    || JdbcSqlSupport.isBlank(update.conversationId())) {
                continue;
            }
            if (update.deliveredSeq() < 0L) {
                throw new IllegalArgumentException("deliveredSeq must not be negative: " + update.deliveredSeq());
            }
            compacted.merge(new SyncKey(update.userId(), update.conversationId()), update.deliveredSeq(), Math::max);
        }
        if (compacted.isEmpty()) {
            return;
        }
        executeChunkedMonotonicUpsert(upsertDeliveredSeqTemplate, sortedEntries(compacted), SeqColumn.DELIVERED);
    }

    @Override
    public Map<String, Long> getDeliveredSeqMap(Collection<UserConversationRepository.ConversationKey> keys) {
        if (keys == null || keys.isEmpty()) {
            return Map.of();
        }
        Set<UserConversationRepository.ConversationKey> unique = new LinkedHashSet<>(keys.size());
        for (UserConversationRepository.ConversationKey key : keys) {
            if (key != null
                    && !JdbcSqlSupport.isBlank(key.ownerUserId())
                    && !JdbcSqlSupport.isBlank(key.conversationId())) {
                unique.add(key);
            }
        }
        if (unique.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> result = new LinkedHashMap<>(unique.size());
        for (List<UserConversationRepository.ConversationKey> chunk :
                JdbcSqlSupport.chunked(unique, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
            List<Row2<String, String>> tuples = new ArrayList<>(chunk.size());
            for (UserConversationRepository.ConversationKey key : chunk) {
                tuples.add(DSL.row(key.ownerUserId(), key.conversationId()));
            }
            dsl.select(
                            IM_USER_CONVERSATION_SYNC_POINT.CONVERSATION_ID,
                            IM_USER_CONVERSATION_SYNC_POINT.DELIVERED_SEQ)
                    .from(IM_USER_CONVERSATION_SYNC_POINT)
                    .where(DSL.row(
                                    IM_USER_CONVERSATION_SYNC_POINT.USER_ID,
                                    IM_USER_CONVERSATION_SYNC_POINT.CONVERSATION_ID)
                            .in(tuples))
                    .fetch()
                    .forEach(record -> {
                        String conversationId = record.get(IM_USER_CONVERSATION_SYNC_POINT.CONVERSATION_ID);
                        long seq = JooqSupport.longOrZero(record.get(IM_USER_CONVERSATION_SYNC_POINT.DELIVERED_SEQ));
                        if (conversationId != null && seq > 0L) {
                            result.merge(conversationId, seq, Math::max);
                        }
                    });
        }
        return result;
    }

    @Override
    public long getMaxSeq(String userId, String conversationId) {
        return find(userId, conversationId).map(UserConversationSyncPoint::getMaxSeq).orElse(0L);
    }

    @Override
    public void updateMaxSeq(String userId, String conversationId, long maxSeq) {
        updateMaxSeqBatch(List.of(new MaxSeqUpdate(userId, conversationId, maxSeq)));
    }

    @Override
    public void updateMaxSeqBatch(List<MaxSeqUpdate> updates) {
        if (updates == null || updates.isEmpty()) {
            return;
        }
        Map<SyncKey, Long> compacted = new LinkedHashMap<>();
        for (MaxSeqUpdate update : updates) {
            if (update == null || JdbcSqlSupport.isBlank(update.userId())
                    || JdbcSqlSupport.isBlank(update.conversationId())) {
                continue;
            }
            if (update.maxSeq() < 0L) {
                throw new IllegalArgumentException("maxSeq must not be negative: " + update.maxSeq());
            }
            compacted.merge(new SyncKey(update.userId(), update.conversationId()), update.maxSeq(), Math::max);
        }
        if (compacted.isEmpty()) {
            return;
        }
        executeChunkedMonotonicUpsert(upsertMaxSeqTemplate, sortedEntries(compacted), SeqColumn.MAX);
    }

    private void executeChunkedMonotonicUpsert(Query template, List<SeqEntry> sorted, SeqColumn column) {
        for (List<SeqEntry> chunk : JdbcSqlSupport.chunked(sorted, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
            JdbcSqlSupport.executeWithUpsertRetry(() ->
                    transactionTemplate.executeWithoutResult(status -> {
                        BatchBindStep batch = dsl.batch(template);
                        for (SeqEntry entry : chunk) {
                            batch.bind(
                                    entry.userId(),
                                    entry.conversationId(),
                                    column == SeqColumn.READ ? entry.seq() : 0L,
                                    column == SeqColumn.MAX ? entry.seq() : 0L,
                                    0L,
                                    -1L,
                                    column == SeqColumn.DELIVERED ? entry.seq() : 0L);
                        }
                        batch.execute();
                    }));
        }
    }

    @Override
    public long getMinSeq(String userId, String conversationId) {
        return find(userId, conversationId).map(UserConversationSyncPoint::getMinSeq).orElse(0L);
    }

    @Override
    public void updateMinSeq(String userId, String conversationId, long minSeq) {
        if (JdbcSqlSupport.isBlank(userId) || JdbcSqlSupport.isBlank(conversationId)) {
            return;
        }
        if (minSeq < 0L) {
            throw new IllegalArgumentException("minSeq must not be negative: " + minSeq);
        }
        dsl.insertInto(
                        IM_USER_CONVERSATION_SYNC_POINT,
                        IM_USER_CONVERSATION_SYNC_POINT.USER_ID,
                        IM_USER_CONVERSATION_SYNC_POINT.CONVERSATION_ID,
                        IM_USER_CONVERSATION_SYNC_POINT.READ_SEQ,
                        IM_USER_CONVERSATION_SYNC_POINT.MAX_SEQ,
                        IM_USER_CONVERSATION_SYNC_POINT.MIN_SEQ,
                        IM_USER_CONVERSATION_SYNC_POINT.DELETED_SEQ,
                        IM_USER_CONVERSATION_SYNC_POINT.DELIVERED_SEQ)
                .values(userId, conversationId, 0L, 0L, minSeq, -1L, 0L)
                .onConflict(
                        IM_USER_CONVERSATION_SYNC_POINT.USER_ID,
                        IM_USER_CONVERSATION_SYNC_POINT.CONVERSATION_ID)
                .doUpdate()
                .set(
                        IM_USER_CONVERSATION_SYNC_POINT.MIN_SEQ,
                        DSL.excluded(IM_USER_CONVERSATION_SYNC_POINT.MIN_SEQ))
                .execute();
    }

    @Override
    public long getDeletedSeq(String userId, String conversationId) {
        return find(userId, conversationId).map(UserConversationSyncPoint::getDeletedSeq).orElse(-1L);
    }

    @Override
    public void updateDeletedSeq(String userId, String conversationId, long deletedSeq) {
        if (JdbcSqlSupport.isBlank(userId) || JdbcSqlSupport.isBlank(conversationId)) {
            return;
        }
        if (deletedSeq < 0L) {
            throw new IllegalArgumentException("deletedSeq must not be negative: " + deletedSeq);
        }
        JdbcSqlSupport.executeWithUpsertRetry(() ->
                transactionTemplate.executeWithoutResult(status -> {
                    BatchBindStep batch = dsl.batch(upsertDeletedSeqTemplate);
                    batch.bind(userId, conversationId, 0L, 0L, 0L, deletedSeq, 0L);
                    batch.execute();
                }));
    }

    @Override
    public long getReadSeq(String userId, String conversationId) {
        return find(userId, conversationId).map(UserConversationSyncPoint::getReadSeq).orElse(0L);
    }

    @Override
    public Map<String, Long> getReadSeqMap(String userId, List<String> conversationIds) {
        List<String> validIds = JdbcSqlSupport.distinctNonBlank(conversationIds);
        Map<String, Long> result = new LinkedHashMap<>();
        if (JdbcSqlSupport.isBlank(userId) || validIds.isEmpty()) {
            return result;
        }
        for (String conversationId : validIds) {
            result.put(conversationId, 0L);
        }
        for (List<String> chunk : JdbcSqlSupport.chunked(validIds)) {
            dsl.select(
                            IM_USER_CONVERSATION_SYNC_POINT.CONVERSATION_ID,
                            IM_USER_CONVERSATION_SYNC_POINT.READ_SEQ)
                    .from(IM_USER_CONVERSATION_SYNC_POINT)
                    .where(IM_USER_CONVERSATION_SYNC_POINT.USER_ID.eq(userId))
                    .and(IM_USER_CONVERSATION_SYNC_POINT.CONVERSATION_ID.in(chunk))
                    .fetch()
                    .forEach(r -> result.put(
                            r.get(IM_USER_CONVERSATION_SYNC_POINT.CONVERSATION_ID),
                            JooqSupport.longOrZero(r.get(IM_USER_CONVERSATION_SYNC_POINT.READ_SEQ))));
        }
        return result;
    }

    @Override
    public Optional<UserConversationSyncPoint> find(String userId, String conversationId) {
        if (JdbcSqlSupport.isBlank(userId) || JdbcSqlSupport.isBlank(conversationId)) {
            return Optional.empty();
        }
        ImUserConversationSyncPointRecord rec = dsl.selectFrom(IM_USER_CONVERSATION_SYNC_POINT)
                .where(IM_USER_CONVERSATION_SYNC_POINT.USER_ID.eq(userId))
                .and(IM_USER_CONVERSATION_SYNC_POINT.CONVERSATION_ID.eq(conversationId))
                .fetchOne();
        return rec == null ? Optional.empty() : Optional.of(toDomain(rec));
    }

    @Override
    public List<UserConversationSyncPoint> findByIds(String userId, List<String> conversationIds) {
        List<String> validIds = JdbcSqlSupport.distinctNonBlank(conversationIds);
        if (JdbcSqlSupport.isBlank(userId) || validIds.isEmpty()) {
            return new ArrayList<>();
        }
        Map<String, UserConversationSyncPoint> byConv = new LinkedHashMap<>(validIds.size());
        for (List<String> chunk : JdbcSqlSupport.chunked(validIds)) {
            for (ImUserConversationSyncPointRecord rec : dsl.selectFrom(IM_USER_CONVERSATION_SYNC_POINT)
                    .where(IM_USER_CONVERSATION_SYNC_POINT.USER_ID.eq(userId))
                    .and(IM_USER_CONVERSATION_SYNC_POINT.CONVERSATION_ID.in(chunk))
                    .fetch()) {
                byConv.putIfAbsent(rec.getConversationId(), toDomain(rec));
            }
        }
        List<UserConversationSyncPoint> ordered = new ArrayList<>(byConv.size());
        for (String conversationId : validIds) {
            UserConversationSyncPoint point = byConv.get(conversationId);
            if (point != null) {
                ordered.add(point);
            }
        }
        return ordered;
    }

    @Override
    public List<UserConversationSyncPoint> findByKeys(Collection<UserConversationRepository.ConversationKey> keys) {
        if (keys == null || keys.isEmpty()) {
            return new ArrayList<>();
        }
        Set<UserConversationRepository.ConversationKey> unique = new LinkedHashSet<>(keys.size());
        for (UserConversationRepository.ConversationKey key : keys) {
            if (key != null
                    && !JdbcSqlSupport.isBlank(key.ownerUserId())
                    && !JdbcSqlSupport.isBlank(key.conversationId())) {
                unique.add(key);
            }
        }
        if (unique.isEmpty()) {
            return new ArrayList<>();
        }
        List<UserConversationSyncPoint> result = new ArrayList<>(unique.size());
        for (List<UserConversationRepository.ConversationKey> chunk :
                JdbcSqlSupport.chunked(unique, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
            List<Row2<String, String>> tuples = new ArrayList<>(chunk.size());
            for (UserConversationRepository.ConversationKey key : chunk) {
                tuples.add(DSL.row(key.ownerUserId(), key.conversationId()));
            }
            result.addAll(dsl.selectFrom(IM_USER_CONVERSATION_SYNC_POINT)
                    .where(DSL.row(
                                    IM_USER_CONVERSATION_SYNC_POINT.USER_ID,
                                    IM_USER_CONVERSATION_SYNC_POINT.CONVERSATION_ID)
                            .in(tuples))
                    .fetch(JdbcUserConversationSyncPointRepository::toDomain));
        }
        return result;
    }

    @Override
    public List<UserConversationSyncPoint> findByUserId(String userId) {
        if (JdbcSqlSupport.isBlank(userId)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(dsl.selectFrom(IM_USER_CONVERSATION_SYNC_POINT)
                .where(IM_USER_CONVERSATION_SYNC_POINT.USER_ID.eq(userId))
                .fetch(JdbcUserConversationSyncPointRepository::toDomain));
    }

    private static UserConversationSyncPoint toDomain(ImUserConversationSyncPointRecord rec) {
        UserConversationSyncPoint point = new UserConversationSyncPoint();
        point.setId(rec.getUserId() + ":" + rec.getConversationId());
        point.setUserId(rec.getUserId());
        point.setConversationId(rec.getConversationId());
        point.setReadSeq(JooqSupport.longOrZero(rec.getReadSeq()));
        point.setMaxSeq(JooqSupport.longOrZero(rec.getMaxSeq()));
        point.setMinSeq(JooqSupport.longOrZero(rec.getMinSeq()));
        point.setDeletedSeq(rec.getDeletedSeq() == null ? -1L : rec.getDeletedSeq());
        point.setDeliveredSeq(JooqSupport.longOrZero(rec.getDeliveredSeq()));
        return point;
    }

    private enum SeqColumn {
        READ,
        MAX,
        DELIVERED
    }

    private static List<SeqEntry> sortedEntries(Map<SyncKey, Long> compacted) {
        List<SeqEntry> list = new ArrayList<>(compacted.size());
        for (Map.Entry<SyncKey, Long> entry : compacted.entrySet()) {
            list.add(new SeqEntry(entry.getKey().userId(), entry.getKey().conversationId(), entry.getValue()));
        }
        list.sort(Comparator.comparing(SeqEntry::userId).thenComparing(SeqEntry::conversationId));
        return list;
    }

    private record SyncKey(String userId, String conversationId) {
    }

    private record SeqEntry(String userId, String conversationId, long seq) {
    }
}
