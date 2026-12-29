package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.enums.ControlEventDeliveryStateEnum;
import com.cheeseocean.im.common.api.enums.ControlEventTypeEnum;
import com.cheeseocean.im.common.core.business.repository.ControlEventCursorCodec;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImControlEventRecord;
import org.jooq.BatchBindStep;
import org.jooq.DSLContext;
import org.jooq.Query;
import org.jooq.impl.DSL;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_CONTROL_EVENT;
import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_CONTROL_EVENT_CURSOR;
import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_CONTROL_EVENT_TARGET;

/**
 * {@link ConversationControlEventRepository} 的 jOOQ 关系型共享 outbox 实现。
 *
 * <p>主事件存 {@code im_control_event}，接收目标拆至 {@code im_control_event_target(target_user_id, cursor_val, event_id)}
 * 走普通 B-Tree 范围索引；64 分片游标在独立 {@code REQUIRES_NEW} 事务内预留本地号段以压缩写往返。</p>
 *
 * @author xxxcrel
 */
public class JdbcConversationControlEventRepository implements ConversationControlEventRepository {

    private static final int DEFAULT_QUERY_LIMIT = 200;
    private static final int MAX_QUERY_LIMIT = 500;
    static final int CURSOR_SHARD_COUNT = ControlEventCursorCodec.CURSOR_SHARD_COUNT;
    static final int MAX_TARGETS_PER_EVENT = ControlEventCursorCodec.MAX_TARGETS_PER_EVENT;
    static final int DEFAULT_CURSOR_RESERVE_BATCH = ControlEventCursorCodec.DEFAULT_CURSOR_RESERVE_BATCH;

    private final DSLContext dsl;
    private final TransactionTemplate transactionTemplate;
    private final TransactionTemplate cursorTransactionTemplate;
    private final Query insertEventIgnoreTemplate;
    private final Query insertTargetIgnoreTemplate;
    private final int cursorReserveBatch;
    private final ShardCursorRange[] shardCursorRanges = new ShardCursorRange[CURSOR_SHARD_COUNT];

    public JdbcConversationControlEventRepository(DSLContext dsl, TransactionTemplate transactionTemplate) {
        this(dsl, transactionTemplate, DEFAULT_CURSOR_RESERVE_BATCH);
    }

    public JdbcConversationControlEventRepository(
            DSLContext dsl,
            TransactionTemplate transactionTemplate,
            int cursorReserveBatch) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
        this.cursorTransactionTemplate = buildRequiresNewTemplate(transactionTemplate);
        this.insertEventIgnoreTemplate = JooqSupport.insertIgnore(
                dsl,
                dsl.insertInto(
                                IM_CONTROL_EVENT,
                                IM_CONTROL_EVENT.EVENT_ID,
                                IM_CONTROL_EVENT.CURSOR_VAL,
                                IM_CONTROL_EVENT.CURSOR_SHARD,
                                IM_CONTROL_EVENT.CONVERSATION_ID,
                                IM_CONTROL_EVENT.TYPE_CODE,
                                IM_CONTROL_EVENT.PAYLOAD,
                                IM_CONTROL_EVENT.DELIVERY_STATE_CODE,
                                IM_CONTROL_EVENT.DELIVERY_ATTEMPT,
                                IM_CONTROL_EVENT.CLAIM_TOKEN,
                                IM_CONTROL_EVENT.CREATED_AT,
                                IM_CONTROL_EVENT.EXPIRES_AT,
                                IM_CONTROL_EVENT.CLAIM_EXPIRES_AT,
                                IM_CONTROL_EVENT.DELIVERED_AT)
                        .values((String) null, null, null, null, null, null, null, null, null, null, null, null, null),
                IM_CONTROL_EVENT.EVENT_ID);
        this.insertTargetIgnoreTemplate = JooqSupport.insertIgnore(
                dsl,
                dsl.insertInto(
                                IM_CONTROL_EVENT_TARGET,
                                IM_CONTROL_EVENT_TARGET.TARGET_USER_ID,
                                IM_CONTROL_EVENT_TARGET.CURSOR_VAL,
                                IM_CONTROL_EVENT_TARGET.EVENT_ID)
                        .values((String) null, null, null),
                IM_CONTROL_EVENT_TARGET.TARGET_USER_ID);
        this.cursorReserveBatch = Math.max(1, cursorReserveBatch);
        for (int i = 0; i < CURSOR_SHARD_COUNT; i++) {
            shardCursorRanges[i] = new ShardCursorRange();
        }
    }

    private static TransactionTemplate buildRequiresNewTemplate(TransactionTemplate base) {
        TransactionTemplate template = new TransactionTemplate(base.getTransactionManager());
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        if (base.getTimeout() > 0) {
            template.setTimeout(base.getTimeout());
        }
        return template;
    }

    @Override
    public ConversationControlEvent append(ConversationControlEvent event) {
        if (!isAppendable(event)) {
            return null;
        }
        validateSingleShardEvent(event);
        return appendIdempotently(event);
    }

    private ConversationControlEvent appendIdempotently(ConversationControlEvent event) {
        long now = System.currentTimeMillis();
        String eventId = event.getEventId();
        List<String> targets = JdbcSqlSupport.distinctNonBlank(event.getTargetUserIds());
        targets.sort(String::compareTo);
        int shard = cursorShard(targets.get(0));
        long cursor = nextCursor(shard);

        return JdbcSqlSupport.executeWithDeadlockRetry(() ->
                transactionTemplate.execute(status -> {
                    JooqSupport.insertIgnore(
                                    dsl,
                                    dsl.insertInto(
                                                    IM_CONTROL_EVENT,
                                                    IM_CONTROL_EVENT.EVENT_ID,
                                                    IM_CONTROL_EVENT.CURSOR_VAL,
                                                    IM_CONTROL_EVENT.CURSOR_SHARD,
                                                    IM_CONTROL_EVENT.CONVERSATION_ID,
                                                    IM_CONTROL_EVENT.TYPE_CODE,
                                                    IM_CONTROL_EVENT.PAYLOAD,
                                                    IM_CONTROL_EVENT.DELIVERY_STATE_CODE,
                                                    IM_CONTROL_EVENT.DELIVERY_ATTEMPT,
                                                    IM_CONTROL_EVENT.CLAIM_TOKEN,
                                                    IM_CONTROL_EVENT.CREATED_AT,
                                                    IM_CONTROL_EVENT.EXPIRES_AT,
                                                    IM_CONTROL_EVENT.CLAIM_EXPIRES_AT,
                                                    IM_CONTROL_EVENT.DELIVERED_AT)
                                            .values(
                                                    eventId,
                                                    cursor,
                                                    shard,
                                                    event.getConversationId(),
                                                    event.getType().getCode(),
                                                    event.getPayload(),
                                                    ControlEventDeliveryStateEnum.PENDING.getCode(),
                                                    0,
                                                    null,
                                                    now,
                                                    event.getExpiresAt(),
                                                    0L,
                                                    0L),
                                    IM_CONTROL_EVENT.EVENT_ID)
                            .execute();
                    ConversationControlEvent persisted = findByIdCurrentRead(eventId);
                    if (persisted == null) {
                        throw new IllegalStateException("Control event duplicate key but row is missing: " + eventId);
                    }
                    if (persisted.getCursor() != cursor) {
                        populateTargets(List.of(persisted));
                        return persisted;
                    }
                    insertTargets(eventId, cursor, targets);
                    persisted.setTargetUserIds(targets);
                    return persisted;
                }));
    }

    @Override
    public List<ConversationControlEvent> appendPartitioned(ConversationControlEvent event) {
        if (!isAppendable(event)) {
            return new ArrayList<>();
        }
        String logicalEventId = JdbcSqlSupport.isBlank(event.getEventId())
                ? UUID.randomUUID().toString()
                : event.getEventId();
        event.setEventId(logicalEventId);
        List<List<String>> targetPartitions = partitionTargets(event.getTargetUserIds());
        List<ConversationControlEvent> partitions = new ArrayList<>(targetPartitions.size());
        for (List<String> targets : targetPartitions) {
            ConversationControlEvent partition = copyWithTargets(event, targets);
            partition.setEventId(partitionEventId(logicalEventId, targets));
            partitions.add(partition);
        }
        return appendBatch(partitions);
    }

    @Override
    public List<ConversationControlEvent> appendBatch(List<ConversationControlEvent> events) {
        if (events == null || events.isEmpty()) {
            return List.of();
        }
        Map<String, ConversationControlEvent> uniqueById = new LinkedHashMap<>(events.size());
        List<String> originalOrderIds = new ArrayList<>(events.size());
        for (ConversationControlEvent event : events) {
            if (!isAppendable(event)) {
                continue;
            }
            validateSingleShardEvent(event);
            originalOrderIds.add(event.getEventId());
            uniqueById.putIfAbsent(event.getEventId(), event);
        }
        if (uniqueById.isEmpty()) {
            return List.of();
        }
        if (uniqueById.size() == 1 && originalOrderIds.size() == 1) {
            ConversationControlEvent saved = appendIdempotently(uniqueById.values().iterator().next());
            return saved == null ? List.of() : List.of(saved);
        }

        long now = System.currentTimeMillis();
        List<PreparedControlEvent> prepared = new ArrayList<>(uniqueById.size());
        for (ConversationControlEvent event : uniqueById.values()) {
            List<String> targets = JdbcSqlSupport.distinctNonBlank(event.getTargetUserIds());
            targets.sort(String::compareTo);
            int shard = cursorShard(targets.get(0));
            long cursor = nextCursor(shard);
            prepared.add(new PreparedControlEvent(event, shard, cursor, targets));
        }
        prepared.sort(Comparator.comparing(item -> item.event().getEventId()));

        Map<String, ConversationControlEvent> persistedById = JdbcSqlSupport.executeWithDeadlockRetry(() ->
                transactionTemplate.execute(status -> {
                    for (List<PreparedControlEvent> chunk : JdbcSqlSupport.chunked(
                            prepared, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
                        BatchBindStep batch = dsl.batch(insertEventIgnoreTemplate);
                        for (PreparedControlEvent item : chunk) {
                            ConversationControlEvent ev = item.event();
                            batch.bind(
                                    ev.getEventId(),
                                    item.cursor(),
                                    item.shard(),
                                    ev.getConversationId(),
                                    ev.getType().getCode(),
                                    ev.getPayload(),
                                    ControlEventDeliveryStateEnum.PENDING.getCode(),
                                    0,
                                    null,
                                    now,
                                    ev.getExpiresAt(),
                                    0L,
                                    0L);
                        }
                        batch.execute();
                    }

                    // 通过全局唯一游标值精确判定真实胜出插入行，彻底免疫 rewriteBatchedInserts 返回 -2。
                    Map<String, ConversationControlEvent> stored = findByIdsCurrentRead(uniqueById.keySet());
                    List<TargetRow> targetRows = new ArrayList<>();
                    List<ConversationControlEvent> existingToPopulate = new ArrayList<>();
                    for (PreparedControlEvent item : prepared) {
                        String eventId = item.event().getEventId();
                        ConversationControlEvent persisted = stored.get(eventId);
                        if (persisted == null) {
                            throw new IllegalStateException("Control event missing after batch insert: " + eventId);
                        }
                        if (persisted.getCursor() == item.cursor()) {
                            for (String targetUserId : item.targets()) {
                                targetRows.add(new TargetRow(targetUserId, item.cursor(), eventId));
                            }
                            persisted.setTargetUserIds(item.targets());
                        } else {
                            existingToPopulate.add(persisted);
                        }
                    }

                    if (!targetRows.isEmpty()) {
                        targetRows.sort(Comparator.comparing(TargetRow::targetUserId)
                                .thenComparing(TargetRow::eventId));
                        for (List<TargetRow> chunk : JdbcSqlSupport.chunked(
                                targetRows, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
                            BatchBindStep batch = dsl.batch(insertTargetIgnoreTemplate);
                            for (TargetRow row : chunk) {
                                batch.bind(row.targetUserId(), row.cursor(), row.eventId());
                            }
                            batch.execute();
                        }
                    }
                    if (!existingToPopulate.isEmpty()) {
                        populateTargets(existingToPopulate);
                    }
                    return stored;
                }));

        List<ConversationControlEvent> ordered = new ArrayList<>(originalOrderIds.size());
        if (persistedById != null) {
            for (String eventId : originalOrderIds) {
                ConversationControlEvent persisted = persistedById.get(eventId);
                if (persisted != null) {
                    ordered.add(persisted);
                }
            }
        }
        return ordered;
    }

    private void insertTargets(String eventId, long cursor, List<String> targets) {
        BatchBindStep batch = dsl.batch(insertTargetIgnoreTemplate);
        for (String target : targets) {
            batch.bind(target, cursor, eventId);
        }
        batch.execute();
    }

    @Override
    public List<ConversationControlEvent> findAfter(String targetUserId, long cursor, int limit) {
        if (JdbcSqlSupport.isBlank(targetUserId)) {
            return new ArrayList<>();
        }
        int effectiveLimit = limit <= 0 ? DEFAULT_QUERY_LIMIT : Math.min(limit, MAX_QUERY_LIMIT);
        long now = System.currentTimeMillis();
        List<ConversationControlEvent> events = dsl.select(IM_CONTROL_EVENT.fields())
                .from(IM_CONTROL_EVENT_TARGET)
                .join(IM_CONTROL_EVENT)
                .on(IM_CONTROL_EVENT.EVENT_ID.eq(IM_CONTROL_EVENT_TARGET.EVENT_ID))
                .where(IM_CONTROL_EVENT_TARGET.TARGET_USER_ID.eq(targetUserId))
                .and(IM_CONTROL_EVENT_TARGET.CURSOR_VAL.gt(Math.max(cursor, 0L)))
                .and(IM_CONTROL_EVENT.EXPIRES_AT.gt(now))
                .orderBy(IM_CONTROL_EVENT_TARGET.CURSOR_VAL.asc())
                .limit(effectiveLimit)
                .fetchInto(IM_CONTROL_EVENT)
                .map(JdbcConversationControlEventRepository::toDomain);
        populateTargets(events);
        return new ArrayList<>(events);
    }

    @Override
    public List<ConversationControlEvent> findClaimable(int limit) {
        return findClaimableInShardRange(0, CURSOR_SHARD_COUNT, limit);
    }

    @Override
    public List<ConversationControlEvent> findClaimableInShardRange(
            int startShardInclusive,
            int endShardExclusive,
            int limit) {
        int effectiveLimit = limit <= 0 ? DEFAULT_QUERY_LIMIT : Math.min(limit, MAX_QUERY_LIMIT);
        int start = Math.max(0, startShardInclusive);
        int end = Math.min(CURSOR_SHARD_COUNT, endShardExclusive);
        if (start >= end) {
            return new ArrayList<>();
        }
        long now = System.currentTimeMillis();
        List<ConversationControlEvent> candidates = new ArrayList<>(effectiveLimit);
        // 按单分片等值条件查询，确保命中 (cursor_shard, delivery_state_code, cursor_val) 有序索引，消除范围查询导致的 filesort。
        for (int shard = start; shard < end && candidates.size() < effectiveLimit; shard++) {
            candidates.addAll(dsl.selectFrom(IM_CONTROL_EVENT)
                    .where(IM_CONTROL_EVENT.CURSOR_SHARD.eq(shard))
                    .and(IM_CONTROL_EVENT.DELIVERY_STATE_CODE.eq(ControlEventDeliveryStateEnum.PENDING.getCode()))
                    .and(IM_CONTROL_EVENT.EXPIRES_AT.gt(now))
                    .orderBy(IM_CONTROL_EVENT.CURSOR_VAL.asc())
                    .limit(effectiveLimit - candidates.size())
                    .fetch(JdbcConversationControlEventRepository::toDomain));
        }
        for (int shard = start; shard < end && candidates.size() < effectiveLimit; shard++) {
            candidates.addAll(dsl.selectFrom(IM_CONTROL_EVENT)
                    .where(IM_CONTROL_EVENT.CURSOR_SHARD.eq(shard))
                    .and(IM_CONTROL_EVENT.DELIVERY_STATE_CODE.eq(ControlEventDeliveryStateEnum.CLAIMED.getCode()))
                    .and(IM_CONTROL_EVENT.EXPIRES_AT.gt(now))
                    .and(IM_CONTROL_EVENT.CLAIM_EXPIRES_AT.le(now))
                    .orderBy(IM_CONTROL_EVENT.CURSOR_VAL.asc())
                    .limit(effectiveLimit - candidates.size())
                    .fetch(JdbcConversationControlEventRepository::toDomain));
        }
        candidates.sort(Comparator.comparingLong(ConversationControlEvent::getCursor));
        List<ConversationControlEvent> page = candidates.size() > effectiveLimit
                ? new ArrayList<>(candidates.subList(0, effectiveLimit))
                : candidates;
        populateTargets(page);
        return page;
    }

    @Override
    public int cursorShardCount() {
        return CURSOR_SHARD_COUNT;
    }

    @Override
    public Optional<ConversationControlEvent> claim(String eventId, long claimLeaseMillis) {
        if (JdbcSqlSupport.isBlank(eventId) || claimLeaseMillis <= 0L) {
            return Optional.empty();
        }
        long now = System.currentTimeMillis();
        String claimToken = UUID.randomUUID().toString();
        long claimExpiresAt = now + claimLeaseMillis;
        ConversationControlEvent claimed = JdbcSqlSupport.executeWithDeadlockRetry(() ->
                transactionTemplate.execute(status -> {
                    ImControlEventRecord rec = dsl.selectFrom(IM_CONTROL_EVENT)
                            .where(IM_CONTROL_EVENT.EVENT_ID.eq(eventId))
                            .forUpdate()
                            .fetchOne();
                    if (rec == null) {
                        return null;
                    }
                    ConversationControlEvent current = toDomain(rec);
                    if (current.getExpiresAt() <= now) {
                        return null;
                    }
                    boolean isPending = current.getDeliveryState() == ControlEventDeliveryStateEnum.PENDING;
                    boolean isExpiredClaim = current.getDeliveryState() == ControlEventDeliveryStateEnum.CLAIMED
                            && current.getClaimExpiresAt() <= now;
                    if (!isPending && !isExpiredClaim) {
                        return null;
                    }
                    int nextAttempt = current.getDeliveryAttempt() + 1;
                    dsl.update(IM_CONTROL_EVENT)
                            .set(IM_CONTROL_EVENT.DELIVERY_STATE_CODE, ControlEventDeliveryStateEnum.CLAIMED.getCode())
                            .set(IM_CONTROL_EVENT.CLAIM_TOKEN, claimToken)
                            .set(IM_CONTROL_EVENT.CLAIM_EXPIRES_AT, claimExpiresAt)
                            .set(IM_CONTROL_EVENT.DELIVERY_ATTEMPT, nextAttempt)
                            .where(IM_CONTROL_EVENT.EVENT_ID.eq(eventId))
                            .execute();
                    current.setDeliveryState(ControlEventDeliveryStateEnum.CLAIMED);
                    current.setClaimToken(claimToken);
                    current.setClaimExpiresAt(claimExpiresAt);
                    current.setDeliveryAttempt(nextAttempt);
                    populateTargets(List.of(current));
                    return current;
                }));
        return Optional.ofNullable(claimed);
    }

    @Override
    public List<ConversationControlEvent> claimBatch(
            List<ConversationControlEvent> candidates,
            long claimLeaseMillis) {
        if (candidates == null || candidates.isEmpty() || claimLeaseMillis <= 0L) {
            return List.of();
        }
        List<String> eventIds = candidates.stream()
                .filter(event -> event != null && !JdbcSqlSupport.isBlank(event.getEventId()))
                .map(ConversationControlEvent::getEventId)
                .distinct()
                .sorted()
                .toList();
        if (eventIds.isEmpty()) {
            return List.of();
        }
        long now = System.currentTimeMillis();
        String batchToken = UUID.randomUUID().toString();
        long claimExpiresAt = now + claimLeaseMillis;
        List<ConversationControlEvent> claimed = JdbcSqlSupport.executeWithDeadlockRetry(() ->
                transactionTemplate.execute(status -> {
                    List<ConversationControlEvent> eligible = new ArrayList<>(eventIds.size());
                    List<String> eligibleIds = new ArrayList<>(eventIds.size());
                    for (List<String> chunk : JdbcSqlSupport.chunked(eventIds)) {
                        List<ImControlEventRecord> records = dsl.selectFrom(IM_CONTROL_EVENT)
                                .where(IM_CONTROL_EVENT.EVENT_ID.in(chunk))
                                .orderBy(IM_CONTROL_EVENT.EVENT_ID.asc())
                                .forUpdate()
                                .skipLocked()
                                .fetch();
                        for (ImControlEventRecord rec : records) {
                            ConversationControlEvent current = toDomain(rec);
                            if (current.getExpiresAt() <= now) {
                                continue;
                            }
                            boolean isPending = current.getDeliveryState() == ControlEventDeliveryStateEnum.PENDING;
                            boolean isExpiredClaim = current.getDeliveryState() == ControlEventDeliveryStateEnum.CLAIMED
                                    && current.getClaimExpiresAt() <= now;
                            if (!isPending && !isExpiredClaim) {
                                continue;
                            }
                            current.setDeliveryState(ControlEventDeliveryStateEnum.CLAIMED);
                            current.setClaimToken(batchToken);
                            current.setClaimExpiresAt(claimExpiresAt);
                            current.setDeliveryAttempt(current.getDeliveryAttempt() + 1);
                            eligible.add(current);
                            eligibleIds.add(current.getEventId());
                        }
                    }
                    if (eligibleIds.isEmpty()) {
                        return List.of();
                    }
                    for (List<String> chunk : JdbcSqlSupport.chunked(eligibleIds)) {
                        dsl.update(IM_CONTROL_EVENT)
                                .set(IM_CONTROL_EVENT.DELIVERY_STATE_CODE, ControlEventDeliveryStateEnum.CLAIMED.getCode())
                                .set(IM_CONTROL_EVENT.CLAIM_TOKEN, batchToken)
                                .set(IM_CONTROL_EVENT.CLAIM_EXPIRES_AT, claimExpiresAt)
                                .set(IM_CONTROL_EVENT.DELIVERY_ATTEMPT, IM_CONTROL_EVENT.DELIVERY_ATTEMPT.plus(1))
                                .where(IM_CONTROL_EVENT.EVENT_ID.in(chunk))
                                .execute();
                    }
                    populateTargets(eligible);
                    eligible.sort(Comparator.comparingLong(ConversationControlEvent::getCursor));
                    return eligible;
                }));
        return claimed == null ? List.of() : claimed;
    }

    @Override
    public boolean markDelivered(String eventId, String claimToken) {
        if (JdbcSqlSupport.isBlank(eventId) || JdbcSqlSupport.isBlank(claimToken)) {
            return false;
        }
        return dsl.update(IM_CONTROL_EVENT)
                .set(IM_CONTROL_EVENT.DELIVERY_STATE_CODE, ControlEventDeliveryStateEnum.DELIVERED.getCode())
                .set(IM_CONTROL_EVENT.DELIVERED_AT, System.currentTimeMillis())
                .set(IM_CONTROL_EVENT.CLAIM_TOKEN, (String) null)
                .set(IM_CONTROL_EVENT.CLAIM_EXPIRES_AT, 0L)
                .where(IM_CONTROL_EVENT.EVENT_ID.eq(eventId))
                .and(IM_CONTROL_EVENT.DELIVERY_STATE_CODE.eq(ControlEventDeliveryStateEnum.CLAIMED.getCode()))
                .and(IM_CONTROL_EVENT.CLAIM_TOKEN.eq(claimToken))
                .execute() == 1;
    }

    @Override
    public long markDeliveredBatch(List<ConversationControlEvent> claimedEvents) {
        if (claimedEvents == null || claimedEvents.isEmpty()) {
            return 0L;
        }
        Map<String, Set<String>> tokensByEventId = new LinkedHashMap<>();
        for (ConversationControlEvent event : claimedEvents) {
            if (event == null || JdbcSqlSupport.isBlank(event.getEventId())
                    || JdbcSqlSupport.isBlank(event.getClaimToken())) {
                continue;
            }
            tokensByEventId.computeIfAbsent(event.getEventId(), ignored -> new LinkedHashSet<>())
                    .add(event.getClaimToken());
        }
        if (tokensByEventId.isEmpty()) {
            return 0L;
        }
        List<String> sortedIds = new ArrayList<>(tokensByEventId.keySet());
        sortedIds.sort(String::compareTo);
        long now = System.currentTimeMillis();
        // 先按 event_id 升序加行锁再更新，与 claimBatch / markDeliveredDirectlyBatch 保持全局统一锁序，消除 AB-BA 死锁。
        Long updated = JdbcSqlSupport.executeWithDeadlockRetry(() ->
                transactionTemplate.execute(status -> {
                    long total = 0L;
                    for (List<String> chunk : JdbcSqlSupport.chunked(sortedIds)) {
                        List<ImControlEventRecord> locked = dsl.selectFrom(IM_CONTROL_EVENT)
                                .where(IM_CONTROL_EVENT.EVENT_ID.in(chunk))
                                .orderBy(IM_CONTROL_EVENT.EVENT_ID.asc())
                                .forUpdate()
                                .fetch();
                        List<String> eligibleIds = new ArrayList<>(locked.size());
                        for (ImControlEventRecord rec : locked) {
                            if (JooqSupport.intOrZero(rec.getDeliveryStateCode())
                                    != ControlEventDeliveryStateEnum.CLAIMED.getCode()) {
                                continue;
                            }
                            Set<String> expectedTokens = tokensByEventId.get(rec.getEventId());
                            if (expectedTokens != null && rec.getClaimToken() != null
                                    && expectedTokens.contains(rec.getClaimToken())) {
                                eligibleIds.add(rec.getEventId());
                            }
                        }
                        if (!eligibleIds.isEmpty()) {
                            total += dsl.update(IM_CONTROL_EVENT)
                                    .set(IM_CONTROL_EVENT.DELIVERY_STATE_CODE,
                                            ControlEventDeliveryStateEnum.DELIVERED.getCode())
                                    .set(IM_CONTROL_EVENT.DELIVERED_AT, now)
                                    .set(IM_CONTROL_EVENT.CLAIM_TOKEN, (String) null)
                                    .set(IM_CONTROL_EVENT.CLAIM_EXPIRES_AT, 0L)
                                    .where(IM_CONTROL_EVENT.EVENT_ID.in(eligibleIds))
                                    .and(IM_CONTROL_EVENT.DELIVERY_STATE_CODE.eq(
                                            ControlEventDeliveryStateEnum.CLAIMED.getCode()))
                                    .execute();
                        }
                    }
                    return total;
                }));
        return updated == null ? 0L : updated;
    }

    @Override
    public boolean markDeliveredDirectly(String eventId) {
        if (JdbcSqlSupport.isBlank(eventId)) {
            return false;
        }
        return dsl.update(IM_CONTROL_EVENT)
                .set(IM_CONTROL_EVENT.DELIVERY_STATE_CODE, ControlEventDeliveryStateEnum.DELIVERED.getCode())
                .set(IM_CONTROL_EVENT.DELIVERED_AT, System.currentTimeMillis())
                .set(IM_CONTROL_EVENT.DELIVERY_ATTEMPT, IM_CONTROL_EVENT.DELIVERY_ATTEMPT.plus(1))
                .where(IM_CONTROL_EVENT.EVENT_ID.eq(eventId))
                .and(IM_CONTROL_EVENT.DELIVERY_STATE_CODE.eq(ControlEventDeliveryStateEnum.PENDING.getCode()))
                .execute() == 1;
    }

    @Override
    public long markDeliveredDirectlyBatch(List<String> eventIds) {
        List<String> validIds = JdbcSqlSupport.distinctNonBlank(eventIds);
        if (validIds.isEmpty()) {
            return 0L;
        }
        validIds.sort(String::compareTo);
        long now = System.currentTimeMillis();
        // 先按 event_id 升序加行锁再批量更新，防止 PostgreSQL Bitmap Heap Scan 物理页序与 claimBatch 形成锁序死锁。
        Long updated = JdbcSqlSupport.executeWithDeadlockRetry(() ->
                transactionTemplate.execute(status -> {
                    long total = 0L;
                    for (List<String> chunk : JdbcSqlSupport.chunked(validIds)) {
                        List<String> lockedIds = dsl.select(IM_CONTROL_EVENT.EVENT_ID)
                                .from(IM_CONTROL_EVENT)
                                .where(IM_CONTROL_EVENT.EVENT_ID.in(chunk))
                                .and(IM_CONTROL_EVENT.DELIVERY_STATE_CODE.eq(
                                        ControlEventDeliveryStateEnum.PENDING.getCode()))
                                .orderBy(IM_CONTROL_EVENT.EVENT_ID.asc())
                                .forUpdate()
                                .fetch(IM_CONTROL_EVENT.EVENT_ID);
                        if (!lockedIds.isEmpty()) {
                            total += dsl.update(IM_CONTROL_EVENT)
                                    .set(IM_CONTROL_EVENT.DELIVERY_STATE_CODE,
                                            ControlEventDeliveryStateEnum.DELIVERED.getCode())
                                    .set(IM_CONTROL_EVENT.DELIVERED_AT, now)
                                    .set(IM_CONTROL_EVENT.DELIVERY_ATTEMPT,
                                            IM_CONTROL_EVENT.DELIVERY_ATTEMPT.plus(1))
                                    .where(IM_CONTROL_EVENT.EVENT_ID.in(lockedIds))
                                    .and(IM_CONTROL_EVENT.DELIVERY_STATE_CODE.eq(
                                            ControlEventDeliveryStateEnum.PENDING.getCode()))
                                    .execute();
                        }
                    }
                    return total;
                }));
        return updated == null ? 0L : updated;
    }

    /**
     * 按主键顺序分批清理已过期控制事件及其目标索引行（替代 Mongo TTL 索引）。
     */
    public int deleteExpired(long nowMillis, int batchLimit) {
        int limit = Math.max(1, batchLimit);
        Integer deleted = JdbcSqlSupport.executeWithDeadlockRetry(() ->
                transactionTemplate.execute(status -> {
                    List<String> expiredIds = new ArrayList<>(dsl.select(IM_CONTROL_EVENT.EVENT_ID)
                            .from(IM_CONTROL_EVENT)
                            .where(IM_CONTROL_EVENT.EXPIRES_AT.gt(0L))
                            .and(IM_CONTROL_EVENT.EXPIRES_AT.le(nowMillis))
                            .orderBy(IM_CONTROL_EVENT.EXPIRES_AT.asc())
                            .limit(limit)
                            .forUpdate()
                            .skipLocked()
                            .fetch(IM_CONTROL_EVENT.EVENT_ID));
                    if (expiredIds.isEmpty()) {
                        return 0;
                    }
                    expiredIds.sort(String::compareTo);
                    int removedEvents = 0;
                    for (List<String> chunk : JdbcSqlSupport.chunked(expiredIds)) {
                        dsl.deleteFrom(IM_CONTROL_EVENT_TARGET)
                                .where(IM_CONTROL_EVENT_TARGET.EVENT_ID.in(chunk))
                                .execute();
                        removedEvents += dsl.deleteFrom(IM_CONTROL_EVENT)
                                .where(IM_CONTROL_EVENT.EVENT_ID.in(chunk))
                                .execute();
                    }
                    return removedEvents;
                }));
        return deleted == null ? 0 : deleted;
    }

    private ConversationControlEvent findByIdCurrentRead(String eventId) {
        ImControlEventRecord rec = dsl.selectFrom(IM_CONTROL_EVENT)
                .where(IM_CONTROL_EVENT.EVENT_ID.eq(eventId))
                .forUpdate()
                .fetchOne();
        return rec == null ? null : toDomain(rec);
    }

    private Map<String, ConversationControlEvent> findByIdsCurrentRead(Collection<String> eventIds) {
        Map<String, ConversationControlEvent> result = new LinkedHashMap<>(eventIds.size());
        List<String> sorted = new ArrayList<>(eventIds);
        sorted.sort(String::compareTo);
        for (List<String> chunk : JdbcSqlSupport.chunked(sorted)) {
            for (ImControlEventRecord rec : dsl.selectFrom(IM_CONTROL_EVENT)
                    .where(IM_CONTROL_EVENT.EVENT_ID.in(chunk))
                    .orderBy(IM_CONTROL_EVENT.EVENT_ID.asc())
                    .forUpdate()
                    .fetch()) {
                result.putIfAbsent(rec.getEventId(), toDomain(rec));
            }
        }
        return result;
    }

    private void populateTargets(List<ConversationControlEvent> events) {
        if (events == null || events.isEmpty()) {
            return;
        }
        Map<String, List<String>> targetsByEvent = new LinkedHashMap<>(events.size());
        for (ConversationControlEvent event : events) {
            if (event != null && !JdbcSqlSupport.isBlank(event.getEventId())) {
                targetsByEvent.put(event.getEventId(), new ArrayList<>());
            }
        }
        if (targetsByEvent.isEmpty()) {
            return;
        }
        for (List<String> chunk : JdbcSqlSupport.chunked(targetsByEvent.keySet())) {
            dsl.select(IM_CONTROL_EVENT_TARGET.EVENT_ID, IM_CONTROL_EVENT_TARGET.TARGET_USER_ID)
                    .from(IM_CONTROL_EVENT_TARGET)
                    .where(IM_CONTROL_EVENT_TARGET.EVENT_ID.in(chunk))
                    .orderBy(IM_CONTROL_EVENT_TARGET.TARGET_USER_ID.asc())
                    .fetch()
                    .forEach(r -> {
                        List<String> list = targetsByEvent.get(r.get(IM_CONTROL_EVENT_TARGET.EVENT_ID));
                        if (list != null) {
                            list.add(r.get(IM_CONTROL_EVENT_TARGET.TARGET_USER_ID));
                        }
                    });
        }
        for (ConversationControlEvent event : events) {
            List<String> targets = targetsByEvent.get(event.getEventId());
            event.setTargetUserIds(targets == null ? new ArrayList<>() : targets);
        }
    }

    private long nextCursor(int shardId) {
        ShardCursorRange range = shardCursorRanges[shardId];
        synchronized (range) {
            if (range.next <= range.limit) {
                return encodeCursor(range.next++, shardId);
            }
            String cursorId = "control_event_cursor:" + shardId;
            // 号段预留必须运行在独立 REQUIRES_NEW 事务，避免外层回滚导致内存游标与 DB 脱节撞号。
            Long endInclusive = JdbcSqlSupport.executeWithUpsertRetry(() ->
                    cursorTransactionTemplate.execute(status -> {
                        int updated = dsl.update(IM_CONTROL_EVENT_CURSOR)
                                .set(IM_CONTROL_EVENT_CURSOR.CURSOR_VAL,
                                        IM_CONTROL_EVENT_CURSOR.CURSOR_VAL.plus((long) cursorReserveBatch))
                                .where(IM_CONTROL_EVENT_CURSOR.CURSOR_ID.eq(cursorId))
                                .execute();
                        if (updated == 0) {
                            dsl.insertInto(
                                            IM_CONTROL_EVENT_CURSOR,
                                            IM_CONTROL_EVENT_CURSOR.CURSOR_ID,
                                            IM_CONTROL_EVENT_CURSOR.CURSOR_VAL)
                                    .values(cursorId, (long) cursorReserveBatch)
                                    .onConflict(IM_CONTROL_EVENT_CURSOR.CURSOR_ID)
                                    .doUpdate()
                                    .set(
                                            IM_CONTROL_EVENT_CURSOR.CURSOR_VAL,
                                            IM_CONTROL_EVENT_CURSOR.CURSOR_VAL.plus(
                                                    DSL.excluded(IM_CONTROL_EVENT_CURSOR.CURSOR_VAL)))
                                    .execute();
                        }
                        return dsl.select(IM_CONTROL_EVENT_CURSOR.CURSOR_VAL)
                                .from(IM_CONTROL_EVENT_CURSOR)
                                .where(IM_CONTROL_EVENT_CURSOR.CURSOR_ID.eq(cursorId))
                                .fetchOne(IM_CONTROL_EVENT_CURSOR.CURSOR_VAL);
                    }));
            long end = endInclusive == null ? cursorReserveBatch : endInclusive;
            long startInclusive = end - cursorReserveBatch + 1L;
            range.next = startInclusive + 1L;
            range.limit = end;
            return encodeCursor(startInclusive, shardId);
        }
    }

    private static ConversationControlEvent toDomain(ImControlEventRecord rec) {
        ConversationControlEvent event = new ConversationControlEvent();
        event.setEventId(rec.getEventId());
        event.setCursor(JooqSupport.longOrZero(rec.getCursorVal()));
        event.setConversationId(rec.getConversationId());
        event.setType(ControlEventTypeEnum.fromCode(JooqSupport.intOrZero(rec.getTypeCode())));
        event.setPayload(rec.getPayload());
        event.setDeliveryState(ControlEventDeliveryStateEnum.fromCode(
                JooqSupport.intOrZero(rec.getDeliveryStateCode())));
        event.setDeliveryAttempt(JooqSupport.intOrZero(rec.getDeliveryAttempt()));
        event.setClaimToken(rec.getClaimToken());
        event.setCreatedAt(JooqSupport.longOrZero(rec.getCreatedAt()));
        event.setExpiresAt(JooqSupport.longOrZero(rec.getExpiresAt()));
        event.setClaimExpiresAt(JooqSupport.longOrZero(rec.getClaimExpiresAt()));
        event.setDeliveredAt(JooqSupport.longOrZero(rec.getDeliveredAt()));
        return event;
    }

    private static boolean isAppendable(ConversationControlEvent event) {
        return event != null
                && !JdbcSqlSupport.isBlank(event.getConversationId())
                && event.getType() != null
                && event.getTargetUserIds() != null
                && !event.getTargetUserIds().isEmpty()
                && event.getTargetUserIds().stream().noneMatch(JdbcSqlSupport::isBlank)
                && event.getExpiresAt() > System.currentTimeMillis();
    }

    static int cursorShard(String targetUserId) {
        return ControlEventCursorCodec.cursorShard(targetUserId);
    }

    static long encodeCursor(long localCursor, int shardId) {
        return ControlEventCursorCodec.encodeCursor(localCursor, shardId);
    }

    static List<List<String>> partitionTargets(List<String> targetUserIds) {
        return ControlEventCursorCodec.partitionTargets(targetUserIds);
    }

    private static ConversationControlEvent copyWithTargets(ConversationControlEvent source, List<String> targets) {
        ConversationControlEvent copy = new ConversationControlEvent();
        copy.setConversationId(source.getConversationId());
        copy.setType(source.getType());
        copy.setTargetUserIds(targets);
        copy.setPayload(source.getPayload());
        copy.setExpiresAt(source.getExpiresAt());
        return copy;
    }

    private static void validateSingleShardEvent(ConversationControlEvent event) {
        if (JdbcSqlSupport.isBlank(event.getEventId())) {
            throw new IllegalArgumentException("Single control event requires a stable eventId");
        }
        if (event.getTargetUserIds().size() > MAX_TARGETS_PER_EVENT) {
            throw new IllegalArgumentException("Single control event target count exceeds " + MAX_TARGETS_PER_EVENT);
        }
        int shard = cursorShard(event.getTargetUserIds().get(0));
        if (event.getTargetUserIds().stream().anyMatch(target -> cursorShard(target) != shard)) {
            throw new IllegalArgumentException("Single control event targets must belong to one cursor shard");
        }
    }

    static String partitionEventId(String logicalEventId, List<String> targets) {
        int shard = cursorShard(targets.get(0));
        String material = logicalEventId + "\n" + String.join("\n", targets);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(material.getBytes(StandardCharsets.UTF_8));
            return logicalEventId + ":p" + shard + ":" + HexFormat.of().formatHex(digest, 0, 12);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static final class ShardCursorRange {
        private long next = 1L;
        private long limit = 0L;
    }

    private record PreparedControlEvent(
            ConversationControlEvent event,
            int shard,
            long cursor,
            List<String> targets) {
    }

    private record TargetRow(String targetUserId, long cursor, String eventId) {
    }
}
