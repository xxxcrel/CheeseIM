package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.enums.ControlEventDeliveryStateEnum;
import com.cheeseocean.im.common.api.enums.ControlEventTypeEnum;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import com.cheeseocean.im.storage.jdbc.table.Column;
import com.cheeseocean.im.storage.jdbc.table.TableSpec;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

/**
 * {@link ConversationControlEventRepository} 的关系型共享 JDBC outbox 实现。
 *
 * <p>主事件存 {@code im_control_event}，接收目标拆至 {@code im_control_event_target(target_user_id, cursor_val, event_id)}
 * 走普通 B-Tree 范围索引；64 分片游标沿用本地号段预留机制以压缩数据库写往返。</p>
 *
 * @author xxxcrel
 */
public class JdbcConversationControlEventRepository implements ConversationControlEventRepository {

    private static final int DEFAULT_QUERY_LIMIT = 200;
    private static final int MAX_QUERY_LIMIT = 500;
    static final int CURSOR_SHARD_COUNT = 64;
    static final int MAX_TARGETS_PER_EVENT = 200;
    static final int DEFAULT_CURSOR_RESERVE_BATCH = 256;

    private static final Column<CursorRow, String> CURSOR_ID = Column.string("cursor_id", CursorRow::cursorId);
    private static final Column<CursorRow, Long> CURSOR_VAL = Column.int64("cursor_val", CursorRow::cursorVal);

    private static final TableSpec<CursorRow> CURSOR_TABLE = TableSpec.<CursorRow>builder("im_control_event_cursor")
            .pk(CURSOR_ID)
            .column(CURSOR_VAL)
            .build();

    private static final Column<EventRow, String> EV_ID = Column.string("event_id", EventRow::eventId);
    private static final Column<EventRow, Long> EV_CURSOR = Column.int64("cursor_val", EventRow::cursorVal);
    private static final Column<EventRow, Integer> EV_SHARD = Column.int32("cursor_shard", EventRow::cursorShard);
    private static final Column<EventRow, String> EV_CONVERSATION_ID =
            Column.string("conversation_id", EventRow::conversationId);
    private static final Column<EventRow, Integer> EV_TYPE_CODE = Column.int32("type_code", EventRow::typeCode);
    private static final Column<EventRow, String> EV_PAYLOAD = Column.string("payload", EventRow::payload);
    private static final Column<EventRow, Integer> EV_STATE_CODE =
            Column.int32("delivery_state_code", EventRow::deliveryStateCode);
    private static final Column<EventRow, Integer> EV_ATTEMPT =
            Column.int32("delivery_attempt", EventRow::deliveryAttempt);
    private static final Column<EventRow, String> EV_CLAIM_TOKEN = Column.string("claim_token", EventRow::claimToken);
    private static final Column<EventRow, Long> EV_CREATED_AT = Column.int64("created_at", EventRow::createdAt);
    private static final Column<EventRow, Long> EV_EXPIRES_AT = Column.int64("expires_at", EventRow::expiresAt);
    private static final Column<EventRow, Long> EV_CLAIM_EXPIRES_AT =
            Column.int64("claim_expires_at", EventRow::claimExpiresAt);
    private static final Column<EventRow, Long> EV_DELIVERED_AT = Column.int64("delivered_at", EventRow::deliveredAt);

    private static final TableSpec<EventRow> EVENT_TABLE = TableSpec.<EventRow>builder("im_control_event")
            .pk(EV_ID)
            .column(EV_CURSOR)
            .column(EV_SHARD)
            .column(EV_CONVERSATION_ID)
            .column(EV_TYPE_CODE)
            .column(EV_PAYLOAD)
            .column(EV_STATE_CODE)
            .column(EV_ATTEMPT)
            .column(EV_CLAIM_TOKEN)
            .column(EV_CREATED_AT)
            .column(EV_EXPIRES_AT)
            .column(EV_CLAIM_EXPIRES_AT)
            .column(EV_DELIVERED_AT)
            .build();

    private static final Column<TargetRow, String> TGT_USER_ID =
            Column.string("target_user_id", TargetRow::targetUserId);
    private static final Column<TargetRow, Long> TGT_CURSOR = Column.int64("cursor_val", TargetRow::cursor);
    private static final Column<TargetRow, String> TGT_EVENT_ID = Column.string("event_id", TargetRow::eventId);

    private static final TableSpec<TargetRow> TARGET_TABLE = TableSpec.<TargetRow>builder("im_control_event_target")
            .pk(TGT_USER_ID)
            .column(TGT_CURSOR)
            .pk(TGT_EVENT_ID)
            .build();

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final TransactionTemplate cursorTransactionTemplate;
    private final SqlDialect dialect;
    private final String upsertAddCursorSql;
    private final String insertEventIgnoreSql;
    private final String insertTargetIgnoreSql;
    private final int cursorReserveBatch;
    private final ShardCursorRange[] shardCursorRanges = new ShardCursorRange[CURSOR_SHARD_COUNT];
    private final RowMapper<ConversationControlEvent> eventRowMapper;

    public JdbcConversationControlEventRepository(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            SqlDialect dialect) {
        this(jdbcTemplate, transactionTemplate, dialect, DEFAULT_CURSOR_RESERVE_BATCH);
    }

    public JdbcConversationControlEventRepository(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            SqlDialect dialect,
            int cursorReserveBatch) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        this.cursorTransactionTemplate = buildRequiresNewTemplate(transactionTemplate);
        this.upsertAddCursorSql = dialect.upsertAdd(CURSOR_TABLE, CURSOR_VAL);
        this.insertEventIgnoreSql = dialect.insertIgnore(EVENT_TABLE);
        this.insertTargetIgnoreSql = dialect.insertIgnore(TARGET_TABLE);
        this.cursorReserveBatch = Math.max(1, cursorReserveBatch);
        for (int i = 0; i < CURSOR_SHARD_COUNT; i++) {
            shardCursorRanges[i] = new ShardCursorRange();
        }
        this.eventRowMapper = JdbcConversationControlEventRepository::mapEvent;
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

        EventRow row = new EventRow(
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
                0L);
        return JdbcSqlSupport.executeWithDeadlockRetry(() ->
                transactionTemplate.execute(status -> {
                    jdbcTemplate.update(insertEventIgnoreSql, EVENT_TABLE.setter(row));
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
        List<ConversationControlEvent> appended = new ArrayList<>();
        for (List<String> targets : partitionTargets(event.getTargetUserIds())) {
            ConversationControlEvent partition = copyWithTargets(event, targets);
            partition.setEventId(partitionEventId(logicalEventId, targets));
            ConversationControlEvent saved = append(partition);
            if (saved != null) {
                appended.add(saved);
            }
        }
        return appended;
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

        List<EventRow> eventRows = prepared.stream()
                .map(item -> {
                    ConversationControlEvent ev = item.event();
                    return new EventRow(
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
                })
                .toList();

        Map<String, ConversationControlEvent> persistedById = JdbcSqlSupport.executeWithDeadlockRetry(() ->
                transactionTemplate.execute(status -> {
                    for (List<EventRow> chunk : JdbcSqlSupport.chunked(
                            eventRows, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
                        jdbcTemplate.batchUpdate(insertEventIgnoreSql, EVENT_TABLE.batchSetter(chunk));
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
                            jdbcTemplate.batchUpdate(insertTargetIgnoreSql, TARGET_TABLE.batchSetter(chunk));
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
        List<TargetRow> rows = new ArrayList<>(targets.size());
        for (String target : targets) {
            rows.add(new TargetRow(target, cursor, eventId));
        }
        jdbcTemplate.batchUpdate(insertTargetIgnoreSql, TARGET_TABLE.batchSetter(rows));
    }

    @Override
    public List<ConversationControlEvent> findAfter(String targetUserId, long cursor, int limit) {
        if (JdbcSqlSupport.isBlank(targetUserId)) {
            return new ArrayList<>();
        }
        int effectiveLimit = limit <= 0 ? DEFAULT_QUERY_LIMIT : Math.min(limit, MAX_QUERY_LIMIT);
        long now = System.currentTimeMillis();
        String sql = """
                SELECT e.event_id, e.cursor_val, e.cursor_shard, e.conversation_id, e.type_code,
                       e.payload, e.delivery_state_code, e.delivery_attempt, e.claim_token,
                       e.created_at, e.expires_at, e.claim_expires_at, e.delivered_at
                FROM im_control_event_target t
                JOIN im_control_event e ON e.event_id = t.event_id
                WHERE t.target_user_id = ?
                  AND t.cursor_val > ?
                  AND e.expires_at > ?
                ORDER BY t.cursor_val ASC
                LIMIT ?
                """;
        List<ConversationControlEvent> events = jdbcTemplate.query(
                sql,
                eventRowMapper,
                targetUserId,
                Math.max(cursor, 0L),
                now,
                effectiveLimit);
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
        int endInclusive = end - 1;
        long now = System.currentTimeMillis();
        List<ConversationControlEvent> candidates = new ArrayList<>(effectiveLimit);
        // 用分片区间单查询替代按 64 分片逐片串行轮询（128 -> 最多 2 次 DB 往返）。
        candidates.addAll(jdbcTemplate.query(
                EVENT_TABLE.selectFromSql()
                        + "WHERE cursor_shard >= ? AND cursor_shard <= ? AND delivery_state_code = ? AND expires_at > ? "
                        + "ORDER BY cursor_val ASC LIMIT ?",
                eventRowMapper,
                start,
                endInclusive,
                ControlEventDeliveryStateEnum.PENDING.getCode(),
                now,
                effectiveLimit));
        if (candidates.size() < effectiveLimit) {
            candidates.addAll(jdbcTemplate.query(
                    EVENT_TABLE.selectFromSql()
                            + "WHERE cursor_shard >= ? AND cursor_shard <= ? AND delivery_state_code = ? "
                            + "AND expires_at > ? AND claim_expires_at <= ? "
                            + "ORDER BY cursor_val ASC LIMIT ?",
                    eventRowMapper,
                    start,
                    endInclusive,
                    ControlEventDeliveryStateEnum.CLAIMED.getCode(),
                    now,
                    now,
                    effectiveLimit - candidates.size()));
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
                    List<ConversationControlEvent> rows = jdbcTemplate.query(
                            EVENT_TABLE.selectByPkSql() + " FOR UPDATE",
                            eventRowMapper,
                            eventId);
                    if (rows.isEmpty()) {
                        return null;
                    }
                    ConversationControlEvent current = rows.get(0);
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
                    jdbcTemplate.update(
                            """
                            UPDATE im_control_event
                            SET delivery_state_code = ?, claim_token = ?, claim_expires_at = ?, delivery_attempt = ?
                            WHERE event_id = ?
                            """,
                            ControlEventDeliveryStateEnum.CLAIMED.getCode(),
                            claimToken,
                            claimExpiresAt,
                            nextAttempt,
                            eventId);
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
    public boolean markDelivered(String eventId, String claimToken) {
        if (JdbcSqlSupport.isBlank(eventId) || JdbcSqlSupport.isBlank(claimToken)) {
            return false;
        }
        return jdbcTemplate.update(
                """
                UPDATE im_control_event
                SET delivery_state_code = ?, delivered_at = ?, claim_token = NULL, claim_expires_at = 0
                WHERE event_id = ? AND delivery_state_code = ? AND claim_token = ?
                """,
                ControlEventDeliveryStateEnum.DELIVERED.getCode(),
                System.currentTimeMillis(),
                eventId,
                ControlEventDeliveryStateEnum.CLAIMED.getCode(),
                claimToken) == 1;
    }

    @Override
    public boolean markDeliveredDirectly(String eventId) {
        if (JdbcSqlSupport.isBlank(eventId)) {
            return false;
        }
        return jdbcTemplate.update(
                """
                UPDATE im_control_event
                SET delivery_state_code = ?, delivered_at = ?, delivery_attempt = delivery_attempt + 1
                WHERE event_id = ? AND delivery_state_code = ?
                """,
                ControlEventDeliveryStateEnum.DELIVERED.getCode(),
                System.currentTimeMillis(),
                eventId,
                ControlEventDeliveryStateEnum.PENDING.getCode()) == 1;
    }

    @Override
    public long markDeliveredDirectlyBatch(List<String> eventIds) {
        List<String> validIds = JdbcSqlSupport.distinctNonBlank(eventIds);
        if (validIds.isEmpty()) {
            return 0L;
        }
        validIds.sort(String::compareTo);
        long now = System.currentTimeMillis();
        long total = 0L;
        for (List<String> chunk : JdbcSqlSupport.chunked(validIds)) {
            String sql = "UPDATE im_control_event SET delivery_state_code = ?, delivered_at = ?, "
                    + "delivery_attempt = delivery_attempt + 1 WHERE delivery_state_code = ? AND event_id IN ("
                    + JdbcSqlSupport.placeholders(chunk.size()) + ")";
            List<Object> params = new ArrayList<>(chunk.size() + 3);
            params.add(ControlEventDeliveryStateEnum.DELIVERED.getCode());
            params.add(now);
            params.add(ControlEventDeliveryStateEnum.PENDING.getCode());
            params.addAll(chunk);
            total += jdbcTemplate.update(sql, params.toArray());
        }
        return total;
    }

    /**
     * 按主键顺序分批清理已过期控制事件及其目标索引行（替代 Mongo TTL 索引）。
     */
    public int deleteExpired(long nowMillis, int batchLimit) {
        int limit = Math.max(1, batchLimit);
        Integer deleted = transactionTemplate.execute(status -> {
            List<String> expiredIds = jdbcTemplate.query(
                    "SELECT event_id FROM im_control_event WHERE expires_at > 0 AND expires_at <= ? "
                            + "ORDER BY event_id ASC LIMIT ? " + dialect.forUpdateSkipLocked(),
                    (rs, rowNum) -> rs.getString(1),
                    nowMillis,
                    limit);
            if (expiredIds.isEmpty()) {
                return 0;
            }
            int removedEvents = 0;
            for (List<String> chunk : JdbcSqlSupport.chunked(expiredIds)) {
                String ph = JdbcSqlSupport.placeholders(chunk.size());
                jdbcTemplate.update("DELETE FROM im_control_event_target WHERE event_id IN (" + ph + ")", chunk.toArray());
                removedEvents += jdbcTemplate.update("DELETE FROM im_control_event WHERE event_id IN (" + ph + ")", chunk.toArray());
            }
            return removedEvents;
        });
        return deleted == null ? 0 : deleted;
    }

    private ConversationControlEvent findByIdCurrentRead(String eventId) {
        List<ConversationControlEvent> rows = jdbcTemplate.query(
                EVENT_TABLE.selectByPkSql() + " FOR UPDATE",
                eventRowMapper,
                eventId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Map<String, ConversationControlEvent> findByIdsCurrentRead(java.util.Collection<String> eventIds) {
        Map<String, ConversationControlEvent> result = new LinkedHashMap<>(eventIds.size());
        List<String> sorted = new ArrayList<>(eventIds);
        sorted.sort(String::compareTo);
        for (List<String> chunk : JdbcSqlSupport.chunked(sorted)) {
            String sql = EVENT_TABLE.selectFromSql() + "WHERE event_id IN ("
                    + JdbcSqlSupport.placeholders(chunk.size()) + ") FOR UPDATE";
            for (ConversationControlEvent row : jdbcTemplate.query(sql, eventRowMapper, chunk.toArray())) {
                result.putIfAbsent(row.getEventId(), row);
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
            String sql = "SELECT event_id, target_user_id FROM im_control_event_target WHERE event_id IN ("
                    + JdbcSqlSupport.placeholders(chunk.size()) + ") ORDER BY target_user_id ASC";
            jdbcTemplate.query(sql, rs -> {
                List<String> list = targetsByEvent.get(rs.getString("event_id"));
                if (list != null) {
                    list.add(rs.getString("target_user_id"));
                }
            }, chunk.toArray());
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
            Long endInclusive = JdbcSqlSupport.executeWithDeadlockRetry(() ->
                    cursorTransactionTemplate.execute(status -> {
                        int updated = jdbcTemplate.update(
                                "UPDATE im_control_event_cursor SET cursor_val = cursor_val + ? WHERE cursor_id = ?",
                                cursorReserveBatch,
                                cursorId);
                        if (updated == 0) {
                            jdbcTemplate.update(
                                    upsertAddCursorSql,
                                    CURSOR_TABLE.setter(new CursorRow(cursorId, cursorReserveBatch)));
                        }
                        return jdbcTemplate.queryForObject(
                                "SELECT cursor_val FROM im_control_event_cursor WHERE cursor_id = ?",
                                Long.class,
                                cursorId);
                    }));
            long end = endInclusive == null ? cursorReserveBatch : endInclusive;
            long startInclusive = end - cursorReserveBatch + 1L;
            range.next = startInclusive + 1L;
            range.limit = end;
            return encodeCursor(startInclusive, shardId);
        }
    }

    private static ConversationControlEvent mapEvent(ResultSet rs, int rowNum) throws SQLException {
        ConversationControlEvent event = new ConversationControlEvent();
        event.setEventId(EV_ID.read(rs));
        event.setCursor(EV_CURSOR.read(rs));
        event.setConversationId(EV_CONVERSATION_ID.read(rs));
        event.setType(ControlEventTypeEnum.fromCode(EV_TYPE_CODE.read(rs)));
        event.setPayload(EV_PAYLOAD.read(rs));
        event.setDeliveryState(ControlEventDeliveryStateEnum.fromCode(EV_STATE_CODE.read(rs)));
        event.setDeliveryAttempt(EV_ATTEMPT.read(rs));
        event.setClaimToken(EV_CLAIM_TOKEN.read(rs));
        event.setCreatedAt(EV_CREATED_AT.read(rs));
        event.setExpiresAt(EV_EXPIRES_AT.read(rs));
        event.setClaimExpiresAt(EV_CLAIM_EXPIRES_AT.read(rs));
        event.setDeliveredAt(EV_DELIVERED_AT.read(rs));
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
        return Math.floorMod(targetUserId.hashCode(), CURSOR_SHARD_COUNT);
    }

    static long encodeCursor(long localCursor, int shardId) {
        if (localCursor > (Long.MAX_VALUE - shardId) / CURSOR_SHARD_COUNT) {
            throw new IllegalStateException("Conversation control event cursor exhausted");
        }
        return localCursor * CURSOR_SHARD_COUNT + shardId;
    }

    static List<List<String>> partitionTargets(List<String> targetUserIds) {
        Map<Integer, List<String>> byShard = new TreeMap<>();
        targetUserIds.stream().distinct().forEach(target ->
                byShard.computeIfAbsent(cursorShard(target), ignored -> new ArrayList<>()).add(target));
        List<List<String>> partitions = new ArrayList<>();
        for (List<String> shardTargets : byShard.values()) {
            shardTargets.sort(String::compareTo);
            for (int offset = 0; offset < shardTargets.size(); offset += MAX_TARGETS_PER_EVENT) {
                partitions.add(new ArrayList<>(shardTargets.subList(
                        offset, Math.min(offset + MAX_TARGETS_PER_EVENT, shardTargets.size()))));
            }
        }
        return partitions;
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

    private record CursorRow(String cursorId, long cursorVal) {
    }

    private record EventRow(
            String eventId,
            long cursorVal,
            int cursorShard,
            String conversationId,
            int typeCode,
            String payload,
            int deliveryStateCode,
            int deliveryAttempt,
            String claimToken,
            long createdAt,
            long expiresAt,
            long claimExpiresAt,
            long deliveredAt) {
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
