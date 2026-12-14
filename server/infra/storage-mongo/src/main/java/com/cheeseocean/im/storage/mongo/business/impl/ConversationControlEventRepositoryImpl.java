package com.cheeseocean.im.storage.mongo.business.impl;

import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.enums.ControlEventDeliveryStateEnum;
import com.cheeseocean.im.common.api.enums.ControlEventTypeEnum;
import com.cheeseocean.im.storage.mongo.business.document.conversation.ConversationControlEventCursorDoc;
import com.cheeseocean.im.storage.mongo.business.document.conversation.ConversationControlEventDoc;
import com.cheeseocean.im.common.core.business.repository.ControlEventCursorCodec;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.mongodb.bulk.BulkWriteResult;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.BulkOperationException;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * {@link ConversationControlEventRepository} 的 MongoDB outbox 实现。
 *
 * @author xxxcrel
 */
@Repository
public class ConversationControlEventRepositoryImpl implements ConversationControlEventRepository {

    private static final int DEFAULT_QUERY_LIMIT = 200;
    private static final int MAX_QUERY_LIMIT = 500;
    static final int CURSOR_SHARD_COUNT = ControlEventCursorCodec.CURSOR_SHARD_COUNT;
    static final int MAX_TARGETS_PER_EVENT = ControlEventCursorCodec.MAX_TARGETS_PER_EVENT;
    static final int DEFAULT_CURSOR_RESERVE_BATCH = ControlEventCursorCodec.DEFAULT_CURSOR_RESERVE_BATCH;

    private final MongoTemplate mongoTemplate;
    private final int cursorReserveBatch;
    private final AtomicInteger claimScanStart = new AtomicInteger();
    /** 已完成旧全局游标迁移引导的分片集合，热路径免重复读 GLOBAL_CURSOR_ID 与 setOnInsert upsert。 */
    private final Set<Integer> initializedCursorShards = ConcurrentHashMap.newKeySet();
    /** 按分片本地预留的游标号段，避免每条控制事件都触发一次 Mongo findAndModify。 */
    private final ShardCursorRange[] shardCursorRanges = new ShardCursorRange[CURSOR_SHARD_COUNT];

    @Autowired
    public ConversationControlEventRepositoryImpl(MongoTemplate mongoTemplate) {
        this(mongoTemplate, DEFAULT_CURSOR_RESERVE_BATCH);
    }

    ConversationControlEventRepositoryImpl(MongoTemplate mongoTemplate, int cursorReserveBatch) {
        this.mongoTemplate = mongoTemplate;
        this.cursorReserveBatch = Math.max(1, cursorReserveBatch);
        for (int i = 0; i < CURSOR_SHARD_COUNT; i++) {
            shardCursorRanges[i] = new ShardCursorRange();
        }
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
        Instant now = Instant.now();
        String eventId = event.getEventId();
        int cursorShard = cursorShard(event.getTargetUserIds().get(0));
        ConversationControlEventDoc doc = new ConversationControlEventDoc();
        doc.setId(eventId);
        doc.setCursor(nextCursor(cursorShard));
        doc.setCursorShard(cursorShard);
        doc.setConversationId(event.getConversationId());
        doc.setTypeCode(event.getType().getCode());
        doc.setTargetUserIds(new ArrayList<>(event.getTargetUserIds()));
        doc.setPayload(event.getPayload());
        doc.setDeliveryStateCode(ControlEventDeliveryStateEnum.PENDING.getCode());
        doc.setDeliveryAttempt(0);
        doc.setCreatedAt(now);
        doc.setExpiresAt(Instant.ofEpochMilli(event.getExpiresAt()));
        try {
            mongoTemplate.insert(doc);
            return toDomain(doc);
        } catch (DuplicateKeyException ignored) {
            // 并发或重试命中相同确定性 eventId 时回查既有文档，正常新事件路径免去前后两次 findById。
            ConversationControlEventDoc existing = mongoTemplate.findById(eventId, ConversationControlEventDoc.class);
            if (existing == null) {
                throw new IllegalStateException("Control event duplicate key but document is missing: " + eventId);
            }
            return toDomain(existing);
        }
    }

    @Override
    public List<ConversationControlEvent> appendPartitioned(ConversationControlEvent event) {
        if (!isAppendable(event)) {
            return new ArrayList<>();
        }
        String logicalEventId = isBlank(event.getEventId()) ? UUID.randomUUID().toString() : event.getEventId();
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
        BulkOperations bulkOps = mongoTemplate.bulkOps(
                BulkOperations.BulkMode.UNORDERED, ConversationControlEventDoc.class);
        if (bulkOps == null) {
            List<ConversationControlEvent> fallback = new ArrayList<>(appendable.size());
            for (ConversationControlEvent event : appendable) {
                ConversationControlEvent saved = appendIdempotently(event);
                if (saved != null) {
                    fallback.add(saved);
                }
            }
            return fallback;
        }
        Instant now = Instant.now();
        List<ConversationControlEventDoc> docs = new ArrayList<>(appendable.size());
        for (ConversationControlEvent event : appendable) {
            docs.add(buildDoc(event, now));
        }
        try {
            bulkOps.insert(docs).execute();
            List<ConversationControlEvent> result = new ArrayList<>(docs.size());
            for (ConversationControlEventDoc doc : docs) {
                result.add(toDomain(doc));
            }
            return result;
        } catch (BulkOperationException | DuplicateKeyException exception) {
            // 批插出现幂等重复键时回退单条幂等恢复，避免整批丢失胜出文档。
            List<ConversationControlEvent> recovered = new ArrayList<>(appendable.size());
            for (ConversationControlEvent event : appendable) {
                ConversationControlEvent saved = appendIdempotently(event);
                if (saved != null) {
                    recovered.add(saved);
                }
            }
            return recovered;
        }
    }

    private ConversationControlEventDoc buildDoc(ConversationControlEvent event, Instant now) {
        int cursorShard = cursorShard(event.getTargetUserIds().get(0));
        ConversationControlEventDoc doc = new ConversationControlEventDoc();
        doc.setId(event.getEventId());
        doc.setCursor(nextCursor(cursorShard));
        doc.setCursorShard(cursorShard);
        doc.setConversationId(event.getConversationId());
        doc.setTypeCode(event.getType().getCode());
        doc.setTargetUserIds(new ArrayList<>(event.getTargetUserIds()));
        doc.setPayload(event.getPayload());
        doc.setDeliveryStateCode(ControlEventDeliveryStateEnum.PENDING.getCode());
        doc.setDeliveryAttempt(0);
        doc.setCreatedAt(now);
        doc.setExpiresAt(Instant.ofEpochMilli(event.getExpiresAt()));
        return doc;
    }

    @Override
    public List<ConversationControlEvent> findAfter(String targetUserId, long cursor, int limit) {
        if (isBlank(targetUserId)) {
            return new ArrayList<>();
        }
        int effectiveLimit = limit <= 0 ? DEFAULT_QUERY_LIMIT : Math.min(limit, MAX_QUERY_LIMIT);
        int shard = cursorShard(targetUserId);
        Query query = Query.query(new Criteria().andOperator(
                        Criteria.where("cursorShard").is(shard),
                        Criteria.where("targetUserIds").is(targetUserId),
                        Criteria.where("cursor").gt(Math.max(cursor, 0L)),
                        Criteria.where("expiresAt").gt(Instant.now())
                ))
                .with(Sort.by(Sort.Direction.ASC, "cursor"))
                .limit(effectiveLimit);
        return mongoTemplate.find(query, ConversationControlEventDoc.class).stream()
                .map(this::toDomain)
                .collect(Collectors.toCollection(ArrayList::new));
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
        Instant now = Instant.now();
        List<ConversationControlEventDoc> candidates = new ArrayList<>(effectiveLimit);
        int firstOffset = Math.floorMod(claimScanStart.getAndIncrement(), span);
        for (int offset = 0; offset < span && candidates.size() < effectiveLimit; offset++) {
            int shard = start + (firstOffset + offset) % span;
            findClaimableInShard(shard, ControlEventDeliveryStateEnum.PENDING, now,
                    effectiveLimit - candidates.size(), candidates);
            if (candidates.size() < effectiveLimit) {
                findClaimableInShard(shard, ControlEventDeliveryStateEnum.CLAIMED, now,
                        effectiveLimit - candidates.size(), candidates);
            }
        }
        return candidates.stream()
                .sorted(Comparator.comparingLong(ConversationControlEventDoc::getCursor))
                .limit(effectiveLimit)
                .map(this::toDomain)
                .collect(Collectors.toCollection(ArrayList::new));
    }

    @Override
    public int cursorShardCount() {
        return CURSOR_SHARD_COUNT;
    }

    private void findClaimableInShard(
            int shard, ControlEventDeliveryStateEnum state, Instant now, int limit,
            List<ConversationControlEventDoc> destination) {
        Criteria criteria = new Criteria().andOperator(
                Criteria.where("cursorShard").is(shard),
                Criteria.where("deliveryStateCode").is(state.getCode()),
                Criteria.where("expiresAt").gt(now));
        if (state == ControlEventDeliveryStateEnum.CLAIMED) {
            criteria = new Criteria().andOperator(criteria, Criteria.where("claimExpiresAt").lte(now));
        }
        Query query = Query.query(criteria)
                .with(Sort.by(Sort.Direction.ASC, "cursor"))
                .limit(limit);
        destination.addAll(mongoTemplate.find(query, ConversationControlEventDoc.class));
    }

    @Override
    public Optional<ConversationControlEvent> claim(String eventId, long claimLeaseMillis) {
        if (isBlank(eventId) || claimLeaseMillis <= 0) {
            return Optional.empty();
        }
        Integer shard = resolveShardForEventId(eventId);
        Instant now = Instant.now();
        String claimToken = UUID.randomUUID().toString();
        Criteria claimable = new Criteria().orOperator(
                Criteria.where("deliveryStateCode").is(ControlEventDeliveryStateEnum.PENDING.getCode()),
                new Criteria().andOperator(
                        Criteria.where("deliveryStateCode").is(ControlEventDeliveryStateEnum.CLAIMED.getCode()),
                        Criteria.where("claimExpiresAt").lte(now)
                )
        );
        List<Criteria> predicates = new ArrayList<>(4);
        if (shard != null) {
            predicates.add(Criteria.where("cursorShard").is(shard));
        }
        predicates.add(Criteria.where("_id").is(eventId));
        predicates.add(Criteria.where("expiresAt").gt(now));
        predicates.add(claimable);
        Query query = Query.query(new Criteria().andOperator(predicates.toArray(new Criteria[0])));
        Update update = new Update()
                .set("deliveryStateCode", ControlEventDeliveryStateEnum.CLAIMED.getCode())
                .set("claimToken", claimToken)
                .set("claimExpiresAt", now.plusMillis(claimLeaseMillis))
                .inc("deliveryAttempt", 1);
        ConversationControlEventDoc claimed = mongoTemplate.findAndModify(
                query, update, FindAndModifyOptions.options().returnNew(true), ConversationControlEventDoc.class);
        return Optional.ofNullable(claimed).map(this::toDomain);
    }

    @Override
    public List<ConversationControlEvent> claimBatch(
            List<ConversationControlEvent> candidates,
            long claimLeaseMillis) {
        if (candidates == null || candidates.isEmpty() || claimLeaseMillis <= 0L) {
            return List.of();
        }
        Map<String, Integer> shardByEventId = new LinkedHashMap<>(candidates.size());
        for (ConversationControlEvent candidate : candidates) {
            if (candidate == null || isBlank(candidate.getEventId())) {
                continue;
            }
            Integer shard = resolveShardFromEvent(candidate);
            if (shard == null) {
                shard = resolveShardForEventId(candidate.getEventId());
            }
            if (shard != null) {
                shardByEventId.putIfAbsent(candidate.getEventId(), shard);
            }
        }
        if (shardByEventId.isEmpty()) {
            return List.of();
        }
        Instant now = Instant.now();
        Instant claimExpiresAt = now.plusMillis(claimLeaseMillis);
        String batchToken = UUID.randomUUID().toString();
        BulkOperations bulk = mongoTemplate.bulkOps(
                BulkOperations.BulkMode.UNORDERED, ConversationControlEventDoc.class);
        for (Map.Entry<String, Integer> entry : shardByEventId.entrySet()) {
            Criteria claimable = new Criteria().orOperator(
                    Criteria.where("deliveryStateCode").is(ControlEventDeliveryStateEnum.PENDING.getCode()),
                    new Criteria().andOperator(
                            Criteria.where("deliveryStateCode").is(ControlEventDeliveryStateEnum.CLAIMED.getCode()),
                            Criteria.where("claimExpiresAt").lte(now)
                    )
            );
            Query query = Query.query(new Criteria().andOperator(
                    Criteria.where("cursorShard").is(entry.getValue()),
                    Criteria.where("_id").is(entry.getKey()),
                    Criteria.where("expiresAt").gt(now),
                    claimable
            ));
            Update update = new Update()
                    .set("deliveryStateCode", ControlEventDeliveryStateEnum.CLAIMED.getCode())
                    .set("claimToken", batchToken)
                    .set("claimExpiresAt", claimExpiresAt)
                    .inc("deliveryAttempt", 1);
            bulk.updateOne(query, update);
        }
        BulkWriteResult writeResult = bulk.execute();
        if (writeResult.getModifiedCount() == 0) {
            return List.of();
        }
        Set<Integer> shards = Set.copyOf(shardByEventId.values());
        Query fetchQuery = Query.query(new Criteria().andOperator(
                Criteria.where("cursorShard").in(shards),
                Criteria.where("_id").in(shardByEventId.keySet()),
                Criteria.where("deliveryStateCode").is(ControlEventDeliveryStateEnum.CLAIMED.getCode()),
                Criteria.where("claimToken").is(batchToken)
        )).with(Sort.by(Sort.Direction.ASC, "cursor"));
        return mongoTemplate.find(fetchQuery, ConversationControlEventDoc.class).stream()
                .map(this::toDomain)
                .collect(Collectors.toCollection(ArrayList::new));
    }

    @Override
    public boolean markDelivered(String eventId, String claimToken) {
        if (isBlank(eventId) || isBlank(claimToken)) {
            return false;
        }
        Integer shard = resolveShardForEventId(eventId);
        List<Criteria> predicates = new ArrayList<>(4);
        if (shard != null) {
            predicates.add(Criteria.where("cursorShard").is(shard));
        }
        predicates.add(Criteria.where("_id").is(eventId));
        predicates.add(Criteria.where("deliveryStateCode").is(ControlEventDeliveryStateEnum.CLAIMED.getCode()));
        predicates.add(Criteria.where("claimToken").is(claimToken));
        Query query = Query.query(new Criteria().andOperator(predicates.toArray(new Criteria[0])));
        Update update = new Update()
                .set("deliveryStateCode", ControlEventDeliveryStateEnum.DELIVERED.getCode())
                .set("deliveredAt", Instant.now())
                .unset("claimToken")
                .unset("claimExpiresAt");
        return mongoTemplate.updateFirst(query, update, ConversationControlEventDoc.class).getModifiedCount() == 1;
    }

    @Override
    public long markDeliveredBatch(List<ConversationControlEvent> claimedEvents) {
        if (claimedEvents == null || claimedEvents.isEmpty()) {
            return 0L;
        }
        Instant now = Instant.now();
        BulkOperations bulk = mongoTemplate.bulkOps(
                BulkOperations.BulkMode.UNORDERED, ConversationControlEventDoc.class);
        int ops = 0;
        for (ConversationControlEvent event : claimedEvents) {
            if (event == null || isBlank(event.getEventId()) || isBlank(event.getClaimToken())) {
                continue;
            }
            Integer shard = resolveShardFromEvent(event);
            if (shard == null) {
                shard = resolveShardForEventId(event.getEventId());
            }
            if (shard == null) {
                continue;
            }
            Query query = Query.query(new Criteria().andOperator(
                    Criteria.where("cursorShard").is(shard),
                    Criteria.where("_id").is(event.getEventId()),
                    Criteria.where("deliveryStateCode").is(ControlEventDeliveryStateEnum.CLAIMED.getCode()),
                    Criteria.where("claimToken").is(event.getClaimToken())
            ));
            Update update = new Update()
                    .set("deliveryStateCode", ControlEventDeliveryStateEnum.DELIVERED.getCode())
                    .set("deliveredAt", now)
                    .unset("claimToken")
                    .unset("claimExpiresAt");
            bulk.updateOne(query, update);
            ops++;
        }
        if (ops == 0) {
            return 0L;
        }
        return bulk.execute().getModifiedCount();
    }

    @Override
    public boolean markDeliveredDirectly(String eventId) {
        if (isBlank(eventId)) {
            return false;
        }
        Integer shard = resolveShardForEventId(eventId);
        List<Criteria> predicates = new ArrayList<>(3);
        if (shard != null) {
            predicates.add(Criteria.where("cursorShard").is(shard));
        }
        predicates.add(Criteria.where("_id").is(eventId));
        predicates.add(Criteria.where("deliveryStateCode").is(ControlEventDeliveryStateEnum.PENDING.getCode()));
        Query query = Query.query(new Criteria().andOperator(predicates.toArray(new Criteria[0])));
        Update update = new Update()
                .set("deliveryStateCode", ControlEventDeliveryStateEnum.DELIVERED.getCode())
                .set("deliveredAt", Instant.now())
                .inc("deliveryAttempt", 1);
        return mongoTemplate.updateFirst(query, update, ConversationControlEventDoc.class).getModifiedCount() == 1;
    }

    private Integer resolveShardFromEvent(ConversationControlEvent event) {
        if (event.getCursor() > 0L) {
            return ControlEventCursorCodec.decodeShard(event.getCursor());
        }
        if (event.getTargetUserIds() != null && !event.getTargetUserIds().isEmpty()
                && !isBlank(event.getTargetUserIds().get(0))) {
            return cursorShard(event.getTargetUserIds().get(0));
        }
        return null;
    }

    private Integer resolveShardForEventId(String eventId) {
        Integer parsed = parsePartitionedEventShard(eventId);
        if (parsed != null) {
            return parsed;
        }
        Query lookup = Query.query(Criteria.where("_id").is(eventId));
        lookup.fields().include("cursorShard");
        ConversationControlEventDoc doc = mongoTemplate.findOne(lookup, ConversationControlEventDoc.class);
        return doc == null ? null : doc.getCursorShard();
    }

    private static Integer parsePartitionedEventShard(String eventId) {
        int marker = eventId.lastIndexOf(":p");
        if (marker < 0 || marker + 2 >= eventId.length()) {
            return null;
        }
        int end = eventId.indexOf(':', marker + 2);
        if (end <= marker + 2) {
            return null;
        }
        try {
            int shard = Integer.parseInt(eventId.substring(marker + 2, end));
            return shard >= 0 && shard < CURSOR_SHARD_COUNT ? shard : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    @Override
    public long markDeliveredDirectlyBatch(List<String> eventIds) {
        if (eventIds == null || eventIds.isEmpty()) {
            return 0L;
        }
        List<String> validIds = eventIds.stream()
                .filter(id -> !isBlank(id))
                .distinct()
                .toList();
        if (validIds.isEmpty()) {
            return 0L;
        }
        Query query = Query.query(new Criteria().andOperator(
                Criteria.where("_id").in(validIds),
                Criteria.where("deliveryStateCode").is(ControlEventDeliveryStateEnum.PENDING.getCode())
        ));
        Update update = new Update()
                .set("deliveryStateCode", ControlEventDeliveryStateEnum.DELIVERED.getCode())
                .set("deliveredAt", Instant.now())
                .inc("deliveryAttempt", 1);
        return mongoTemplate.updateMulti(query, update, ConversationControlEventDoc.class).getModifiedCount();
    }

    private long nextCursor(int shardId) {
        ShardCursorRange range = shardCursorRanges[shardId];
        synchronized (range) {
            if (range.next <= range.limit) {
                return encodeCursor(range.next++, shardId);
            }
            String cursorId = ConversationControlEventCursorDoc.shardCursorId(shardId);
            Query query = Query.query(Criteria.where("_id").is(cursorId));
            long legacyCursor = 0L;
            if (!initializedCursorShards.contains(shardId)) {
                ConversationControlEventCursorDoc legacy = mongoTemplate.findById(
                        ConversationControlEventCursorDoc.GLOBAL_CURSOR_ID, ConversationControlEventCursorDoc.class);
                legacyCursor = legacy == null ? 0L : Math.max(legacy.getCursor(), 0L);
                mongoTemplate.upsert(query, new Update()
                        .setOnInsert("_id", cursorId)
                        .setOnInsert("cursor", legacyCursor), ConversationControlEventCursorDoc.class);
                initializedCursorShards.add(shardId);
            }
            Update update = new Update().inc("cursor", (long) cursorReserveBatch);
            ConversationControlEventCursorDoc cursorDoc = mongoTemplate.findAndModify(
                    query,
                    update,
                    FindAndModifyOptions.options().upsert(true).returnNew(true),
                    ConversationControlEventCursorDoc.class
            );
            long endInclusive = cursorDoc == null
                    ? legacyCursor + cursorReserveBatch
                    : cursorDoc.getCursor();
            long startInclusive = endInclusive - cursorReserveBatch + 1L;
            range.next = startInclusive + 1L;
            range.limit = endInclusive;
            return encodeCursor(startInclusive, shardId);
        }
    }

    private static final class ShardCursorRange {
        private long next = 1L;
        private long limit = 0L;
    }

    private ConversationControlEvent toDomain(ConversationControlEventDoc doc) {
        ConversationControlEvent event = new ConversationControlEvent();
        event.setEventId(doc.getId());
        event.setCursor(doc.getCursor());
        event.setConversationId(doc.getConversationId());
        event.setType(ControlEventTypeEnum.fromCode(doc.getTypeCode()));
        event.setTargetUserIds(doc.getTargetUserIds() == null ? new ArrayList<>() : new ArrayList<>(doc.getTargetUserIds()));
        event.setPayload(doc.getPayload());
        event.setDeliveryState(ControlEventDeliveryStateEnum.fromCode(doc.getDeliveryStateCode()));
        event.setDeliveryAttempt(doc.getDeliveryAttempt());
        event.setClaimToken(doc.getClaimToken());
        event.setCreatedAt(toEpochMilli(doc.getCreatedAt()));
        event.setExpiresAt(toEpochMilli(doc.getExpiresAt()));
        event.setClaimExpiresAt(toEpochMilli(doc.getClaimExpiresAt()));
        event.setDeliveredAt(toEpochMilli(doc.getDeliveredAt()));
        return event;
    }

    private static boolean isAppendable(ConversationControlEvent event) {
        return event != null
                && !isBlank(event.getConversationId())
                && event.getType() != null
                && event.getTargetUserIds() != null
                && !event.getTargetUserIds().isEmpty()
                && event.getTargetUserIds().stream().noneMatch(ConversationControlEventRepositoryImpl::isBlank)
                && event.getExpiresAt() > Instant.now().toEpochMilli();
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
        if (isBlank(event.getEventId())) {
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

    private static long toEpochMilli(Instant instant) {
        return instant == null ? 0L : instant.toEpochMilli();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
