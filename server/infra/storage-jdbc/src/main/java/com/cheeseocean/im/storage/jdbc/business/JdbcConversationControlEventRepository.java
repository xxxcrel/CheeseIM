package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.enums.ControlEventDeliveryStateEnum;
import com.cheeseocean.im.common.api.enums.ControlEventTypeEnum;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.PreparedStatement;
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
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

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

    private static final String SELECT_EVENT_COLUMNS = """
            SELECT event_id, cursor_val, cursor_shard, conversation_id, type_code,
                   payload, delivery_state_code, delivery_attempt, claim_token,
                   created_at, expires_at, claim_expires_at, delivered_at
            FROM im_control_event
            """;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final SqlDialect dialect;
    private final int cursorReserveBatch;
    private final AtomicInteger claimScanStart = new AtomicInteger();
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
        this.cursorReserveBatch = Math.max(1, cursorReserveBatch);
        for (int i = 0; i < CURSOR_SHARD_COUNT; i++) {
            shardCursorRanges[i] = new ShardCursorRange();
        }
        this.eventRowMapper = this::mapEvent;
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
        int shard = cursorShard(event.getTargetUserIds().get(0));
        long cursor = nextCursor(shard);
        List<String> targets = new ArrayList<>(event.getTargetUserIds());

        return transactionTemplate.execute(status -> {
            int inserted = jdbcTemplate.update(
                    dialect.insertControlEventIgnoreSql(),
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
            if (inserted == 0) {
                ConversationControlEvent existing = findByIdWithTargets(eventId);
                if (existing == null) {
                    throw new IllegalStateException("Control event duplicate key but row is missing: " + eventId);
                }
                return existing;
            }
            insertTargets(eventId, cursor, targets);
            ConversationControlEvent saved = new ConversationControlEvent();
            saved.setEventId(eventId);
            saved.setCursor(cursor);
            saved.setConversationId(event.getConversationId());
            saved.setType(event.getType());
            saved.setTargetUserIds(targets);
            saved.setPayload(event.getPayload());
            saved.setDeliveryState(ControlEventDeliveryStateEnum.PENDING);
            saved.setDeliveryAttempt(0);
            saved.setCreatedAt(now);
            saved.setExpiresAt(event.getExpiresAt());
            return saved;
        });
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
        List<ConversationControlEvent> appendable = new ArrayList<>(events.size());
        for (ConversationControlEvent event : events) {
            if (!isAppendable(event)) {
                continue;
            }
            validateSingleShardEvent(event);
            appendable.add(event);
        }
        if (appendable.isEmpty()) {
            return List.of();
        }
        if (appendable.size() == 1) {
            ConversationControlEvent saved = appendIdempotently(appendable.get(0));
            return saved == null ? List.of() : List.of(saved);
        }
        long now = System.currentTimeMillis();
        List<PreparedControlEvent> prepared = new ArrayList<>(appendable.size());
        for (ConversationControlEvent event : appendable) {
            int shard = cursorShard(event.getTargetUserIds().get(0));
            long cursor = nextCursor(shard);
            prepared.add(new PreparedControlEvent(event, shard, cursor, new ArrayList<>(event.getTargetUserIds())));
        }
        return transactionTemplate.execute(status -> {
            int[] counts = jdbcTemplate.batchUpdate(
                    dialect.insertControlEventIgnoreSql(),
                    new BatchPreparedStatementSetter() {
                        @Override
                        public void setValues(PreparedStatement ps, int i) throws SQLException {
                            PreparedControlEvent item = prepared.get(i);
                            ConversationControlEvent ev = item.event();
                            ps.setString(1, ev.getEventId());
                            ps.setLong(2, item.cursor());
                            ps.setInt(3, item.shard());
                            ps.setString(4, ev.getConversationId());
                            ps.setInt(5, ev.getType().getCode());
                            ps.setString(6, ev.getPayload());
                            ps.setInt(7, ControlEventDeliveryStateEnum.PENDING.getCode());
                            ps.setInt(8, 0);
                            ps.setString(9, null);
                            ps.setLong(10, now);
                            ps.setLong(11, ev.getExpiresAt());
                            ps.setLong(12, 0L);
                            ps.setLong(13, 0L);
                        }

                        @Override
                        public int getBatchSize() {
                            return prepared.size();
                        }
                    });

            List<TargetRow> targetRows = new ArrayList<>();
            List<ConversationControlEvent> result = new ArrayList<>(prepared.size());
            for (int i = 0; i < prepared.size(); i++) {
                PreparedControlEvent item = prepared.get(i);
                int count = i < counts.length ? counts[i] : 0;
                if (count == 0) {
                    ConversationControlEvent existing = findByIdWithTargets(item.event().getEventId());
                    if (existing != null) {
                        result.add(existing);
                    }
                    continue;
                }
                for (String targetUserId : item.targets()) {
                    targetRows.add(new TargetRow(targetUserId, item.cursor(), item.event().getEventId()));
                }
                ConversationControlEvent saved = new ConversationControlEvent();
                saved.setEventId(item.event().getEventId());
                saved.setCursor(item.cursor());
                saved.setConversationId(item.event().getConversationId());
                saved.setType(item.event().getType());
                saved.setTargetUserIds(item.targets());
                saved.setPayload(item.event().getPayload());
                saved.setDeliveryState(ControlEventDeliveryStateEnum.PENDING);
                saved.setDeliveryAttempt(0);
                saved.setCreatedAt(now);
                saved.setExpiresAt(item.event().getExpiresAt());
                result.add(saved);
            }
            if (!targetRows.isEmpty()) {
                jdbcTemplate.batchUpdate(
                        dialect.insertControlEventTargetIgnoreSql(),
                        new BatchPreparedStatementSetter() {
                            @Override
                            public void setValues(PreparedStatement ps, int i) throws SQLException {
                                TargetRow row = targetRows.get(i);
                                ps.setString(1, row.targetUserId());
                                ps.setLong(2, row.cursor());
                                ps.setString(3, row.eventId());
                            }

                            @Override
                            public int getBatchSize() {
                                return targetRows.size();
                            }
                        });
            }
            return result;
        });
    }

    private void insertTargets(String eventId, long cursor, List<String> targets) {
        jdbcTemplate.batchUpdate(
                dialect.insertControlEventTargetIgnoreSql(),
                new BatchPreparedStatementSetter() {
                    @Override
                    public void setValues(PreparedStatement ps, int i) throws SQLException {
                        ps.setString(1, targets.get(i));
                        ps.setLong(2, cursor);
                        ps.setString(3, eventId);
                    }

                    @Override
                    public int getBatchSize() {
                        return targets.size();
                    }
                });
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
        int span = end - start;
        long now = System.currentTimeMillis();
        List<ConversationControlEvent> candidates = new ArrayList<>(effectiveLimit);
        int firstOffset = Math.floorMod(claimScanStart.getAndIncrement(), span);
        for (int offset = 0; offset < span && candidates.size() < effectiveLimit; offset++) {
            int shard = start + (firstOffset + offset) % span;
            int remaining = effectiveLimit - candidates.size();
            candidates.addAll(jdbcTemplate.query(
                    SELECT_EVENT_COLUMNS
                            + "WHERE cursor_shard = ? AND delivery_state_code = ? AND expires_at > ? "
                            + "ORDER BY cursor_val ASC LIMIT ?",
                    eventRowMapper,
                    shard,
                    ControlEventDeliveryStateEnum.PENDING.getCode(),
                    now,
                    remaining));
            if (candidates.size() < effectiveLimit) {
                candidates.addAll(jdbcTemplate.query(
                        SELECT_EVENT_COLUMNS
                                + "WHERE cursor_shard = ? AND delivery_state_code = ? AND expires_at > ? AND claim_expires_at <= ? "
                                + "ORDER BY cursor_val ASC LIMIT ?",
                        eventRowMapper,
                        shard,
                        ControlEventDeliveryStateEnum.CLAIMED.getCode(),
                        now,
                        now,
                        effectiveLimit - candidates.size()));
            }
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
        ConversationControlEvent claimed = transactionTemplate.execute(status -> {
            List<ConversationControlEvent> rows = jdbcTemplate.query(
                    SELECT_EVENT_COLUMNS + "WHERE event_id = ? FOR UPDATE",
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
            return current;
        });
        if (claimed == null) {
            return Optional.empty();
        }
        populateTargets(List.of(claimed));
        return Optional.of(claimed);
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
     * 分批清理已过期控制事件及其目标索引行（替代 Mongo TTL 索引）。
     */
    public int deleteExpired(long nowMillis, int batchLimit) {
        int limit = Math.max(1, batchLimit);
        Integer deleted = transactionTemplate.execute(status -> {
            List<String> expiredIds = jdbcTemplate.query(
                    "SELECT event_id FROM im_control_event WHERE expires_at > 0 AND expires_at <= ? LIMIT ?",
                    (rs, rowNum) -> rs.getString(1),
                    nowMillis,
                    limit);
            if (expiredIds.isEmpty()) {
                return 0;
            }
            for (List<String> chunk : JdbcSqlSupport.chunked(expiredIds)) {
                String ph = JdbcSqlSupport.placeholders(chunk.size());
                jdbcTemplate.update("DELETE FROM im_control_event_target WHERE event_id IN (" + ph + ")", chunk.toArray());
                jdbcTemplate.update("DELETE FROM im_control_event WHERE event_id IN (" + ph + ")", chunk.toArray());
            }
            return expiredIds.size();
        });
        return deleted == null ? 0 : deleted;
    }

    private ConversationControlEvent findByIdWithTargets(String eventId) {
        List<ConversationControlEvent> rows = jdbcTemplate.query(
                SELECT_EVENT_COLUMNS + "WHERE event_id = ?",
                eventRowMapper,
                eventId);
        if (rows.isEmpty()) {
            return null;
        }
        ConversationControlEvent event = rows.get(0);
        populateTargets(List.of(event));
        return event;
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
            Long endInclusive = transactionTemplate.execute(status -> {
                jdbcTemplate.update(dialect.insertControlEventCursorIgnoreSql(), cursorId, 0L);
                Long current = jdbcTemplate.queryForObject(
                        "SELECT cursor_val FROM im_control_event_cursor WHERE cursor_id = ? FOR UPDATE",
                        Long.class,
                        cursorId);
                long nextEnd = (current == null ? 0L : current) + cursorReserveBatch;
                jdbcTemplate.update(
                        "UPDATE im_control_event_cursor SET cursor_val = ? WHERE cursor_id = ?",
                        nextEnd,
                        cursorId);
                return nextEnd;
            });
            long end = endInclusive == null ? cursorReserveBatch : endInclusive;
            long startInclusive = end - cursorReserveBatch + 1L;
            range.next = startInclusive + 1L;
            range.limit = end;
            return encodeCursor(startInclusive, shardId);
        }
    }

    private ConversationControlEvent mapEvent(ResultSet rs, int rowNum) throws SQLException {
        ConversationControlEvent event = new ConversationControlEvent();
        event.setEventId(rs.getString("event_id"));
        event.setCursor(rs.getLong("cursor_val"));
        event.setConversationId(rs.getString("conversation_id"));
        event.setType(ControlEventTypeEnum.fromCode(rs.getInt("type_code")));
        event.setPayload(rs.getString("payload"));
        event.setDeliveryState(ControlEventDeliveryStateEnum.fromCode(rs.getInt("delivery_state_code")));
        event.setDeliveryAttempt(rs.getInt("delivery_attempt"));
        event.setClaimToken(rs.getString("claim_token"));
        event.setCreatedAt(rs.getLong("created_at"));
        event.setExpiresAt(rs.getLong("expires_at"));
        event.setClaimExpiresAt(rs.getLong("claim_expires_at"));
        event.setDeliveredAt(rs.getLong("delivered_at"));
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
        Map<Integer, List<String>> byShard = new LinkedHashMap<>();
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

    private record PreparedControlEvent(
            ConversationControlEvent event,
            int shard,
            long cursor,
            List<String> targets) {
    }

    private record TargetRow(String targetUserId, long cursor, String eventId) {
    }
}
