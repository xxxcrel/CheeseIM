package com.cheeseocean.im.storage.business.mongo.impl;

import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.enums.ControlEventDeliveryStateEnum;
import com.cheeseocean.im.common.api.enums.ControlEventTypeEnum;
import com.cheeseocean.im.storage.business.mongo.document.conversation.ConversationControlEventCursorDoc;
import com.cheeseocean.im.storage.business.mongo.document.conversation.ConversationControlEventDoc;
import com.mongodb.client.result.UpdateResult;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.data.mongodb.core.index.CompoundIndexes;

/**
 * @author xxxcrel
 */
class ConversationControlEventRepositoryImplTest {

    @Test
    void partitionTargetsShouldKeepEachUserInOneCursorShardAndBoundDocumentSize() {
        List<String> targets = new ArrayList<>();
        for (int i = 0; i < 20_000; i++) {
            targets.add("user-" + i);
        }
        targets.add("user-1");

        List<List<String>> partitions = ConversationControlEventRepositoryImpl.partitionTargets(targets);

        Set<String> flattened = new HashSet<>();
        for (List<String> partition : partitions) {
            assertTrue(partition.size() <= ConversationControlEventRepositoryImpl.MAX_TARGETS_PER_EVENT);
            int shard = ConversationControlEventRepositoryImpl.cursorShard(partition.get(0));
            assertTrue(partition.stream().allMatch(target ->
                    ConversationControlEventRepositoryImpl.cursorShard(target) == shard));
            flattened.addAll(partition);
        }
        assertEquals(20_000, flattened.size());
    }

    @Test
    void encodedShardCursorShouldRemainAboveLegacyGlobalCursorAndMonotonicForUser() {
        long legacyCursor = 1_000_000L;
        int shard = ConversationControlEventRepositoryImpl.cursorShard("user-42");

        long first = ConversationControlEventRepositoryImpl.encodeCursor(legacyCursor + 1L, shard);
        long second = ConversationControlEventRepositoryImpl.encodeCursor(legacyCursor + 2L, shard);

        assertTrue(first > legacyCursor);
        assertTrue(second > first);
    }

    @Test
    void partitionEventIdShouldBeDeterministicAcrossTargetOrdering() {
        List<String> targets = usersInSameShard(3);
        List<String> reversed = new ArrayList<>(targets);
        java.util.Collections.reverse(reversed);
        List<String> canonical = new ArrayList<>(targets);
        canonical.sort(String::compareTo);
        reversed.sort(String::compareTo);

        String first = ConversationControlEventRepositoryImpl.partitionEventId("revoke:mutation-1", canonical);
        String retried = ConversationControlEventRepositoryImpl.partitionEventId("revoke:mutation-1", reversed);

        assertEquals(first, retried);
        assertNotEquals(first, ConversationControlEventRepositoryImpl.partitionEventId("revoke:mutation-2", canonical));
    }

    @Test
    void publicAppendShouldRejectMissingIdCrossShardAndOversizedTargets() {
        ConversationControlEventRepositoryImpl repository =
                new ConversationControlEventRepositoryImpl(mock(MongoTemplate.class));
        ConversationControlEvent missingId = event(usersInSameShard(1));
        assertThrows(IllegalArgumentException.class, () -> repository.append(missingId));

        ConversationControlEvent crossShard = event(usersInDifferentShards());
        crossShard.setEventId("event-cross-shard");
        assertThrows(IllegalArgumentException.class, () -> repository.append(crossShard));

        ConversationControlEvent oversized = event(usersInSameShard(
                ConversationControlEventRepositoryImpl.MAX_TARGETS_PER_EVENT + 1));
        oversized.setEventId("event-oversized");
        assertThrows(IllegalArgumentException.class, () -> repository.append(oversized));
    }

    @Test
    void appendPartitionedShouldResumeAfterPartialMongoFailureWithoutDuplicatingSavedPartition() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        Map<String, ConversationControlEventDoc> stored = new java.util.concurrent.ConcurrentHashMap<>();
        AtomicLong cursor = new AtomicLong(10L);
        AtomicBoolean failSecondInsertOnce = new AtomicBoolean(true);
        AtomicLong eventInsertAttempts = new AtomicLong();
        when(mongo.findById(anyString(), eq(ConversationControlEventCursorDoc.class))).thenReturn(null);
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(),
                eq(ConversationControlEventCursorDoc.class))).thenAnswer(invocation -> {
            Update update = invocation.getArgument(1);
            long delta = ((Number) update.getUpdateObject().get("$inc", Document.class).get("cursor")).longValue();
            ConversationControlEventCursorDoc doc = new ConversationControlEventCursorDoc();
            doc.setCursor(cursor.addAndGet(delta));
            return doc;
        });
        when(mongo.findById(anyString(), eq(ConversationControlEventDoc.class)))
                .thenAnswer(invocation -> stored.get(invocation.getArgument(0)));
        when(mongo.upsert(any(Query.class), any(Update.class), eq(ConversationControlEventCursorDoc.class)))
                .thenReturn(mock(UpdateResult.class));
        when(mongo.insert(any(ConversationControlEventDoc.class)))
                .thenAnswer(invocation -> {
                    if (eventInsertAttempts.incrementAndGet() == 2L && failSecondInsertOnce.getAndSet(false)) {
                        throw new IllegalStateException("simulated second partition failure");
                    }
                    ConversationControlEventDoc doc = invocation.getArgument(0);
                    if (stored.putIfAbsent(doc.getId(), doc) != null) {
                        throw new DuplicateKeyException("duplicate eventId: " + doc.getId());
                    }
                    return doc;
                });
        ConversationControlEventRepositoryImpl repository = new ConversationControlEventRepositoryImpl(mongo);
        ConversationControlEvent logical = event(usersInSameShard(201));
        logical.setEventId("revoke:partial-failure");

        assertThrows(IllegalStateException.class, () -> repository.appendPartitioned(logical));
        assertEquals(1, stored.size());
        long cursorAfterFailure = cursor.get();

        List<ConversationControlEvent> retried = repository.appendPartitioned(logical);

        assertEquals(2, retried.size());
        assertEquals(2, stored.size());
        assertEquals(cursorAfterFailure, cursor.get(),
                "分片已预留号段内重入不得触发额外 Mongo 游标分配");
        assertEquals(2, retried.stream().map(ConversationControlEvent::getEventId).distinct().count());
    }

    @Test
    void nextCursorShouldReserveBatchPerShardAndInsertWithoutFindByIdOnFreshEvents() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        Map<String, ConversationControlEventDoc> stored = new java.util.concurrent.ConcurrentHashMap<>();
        AtomicLong cursor = new AtomicLong(0L);
        when(mongo.findById(anyString(), eq(ConversationControlEventCursorDoc.class))).thenReturn(null);
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(),
                eq(ConversationControlEventCursorDoc.class))).thenAnswer(invocation -> {
            Update update = invocation.getArgument(1);
            long delta = ((Number) update.getUpdateObject().get("$inc", Document.class).get("cursor")).longValue();
            ConversationControlEventCursorDoc doc = new ConversationControlEventCursorDoc();
            doc.setCursor(cursor.addAndGet(delta));
            return doc;
        });
        when(mongo.upsert(any(Query.class), any(Update.class), eq(ConversationControlEventCursorDoc.class)))
                .thenReturn(mock(UpdateResult.class));
        when(mongo.insert(any(ConversationControlEventDoc.class)))
                .thenAnswer(invocation -> {
                    ConversationControlEventDoc doc = invocation.getArgument(0);
                    if (stored.putIfAbsent(doc.getId(), doc) != null) {
                        throw new DuplicateKeyException("duplicate eventId: " + doc.getId());
                    }
                    return doc;
                });

        ConversationControlEventRepositoryImpl repository = new ConversationControlEventRepositoryImpl(mongo, 4);
        List<String> sameShardUsers = usersInSameShard(1);
        long prevCursor = 0L;
        for (int i = 0; i < 5; i++) {
            ConversationControlEvent evt = event(sameShardUsers);
            evt.setEventId("evt-cursor-cache-" + i);
            ConversationControlEvent saved = repository.append(evt);
            assertTrue(saved.getCursor() > prevCursor);
            prevCursor = saved.getCursor();
        }

        org.mockito.Mockito.verify(mongo, org.mockito.Mockito.times(1))
                .findById(eq(ConversationControlEventCursorDoc.GLOBAL_CURSOR_ID),
                        eq(ConversationControlEventCursorDoc.class));
        org.mockito.Mockito.verify(mongo, org.mockito.Mockito.times(1))
                .upsert(any(Query.class), any(Update.class), eq(ConversationControlEventCursorDoc.class));
        org.mockito.Mockito.verify(mongo, org.mockito.Mockito.times(2))
                .findAndModify(any(Query.class), any(Update.class), any(),
                        eq(ConversationControlEventCursorDoc.class));
        org.mockito.Mockito.verify(mongo, org.mockito.Mockito.never())
                .findById(anyString(), eq(ConversationControlEventDoc.class));
    }

    @Test
    void claimableIndexesShouldStartWithShardAndDeliveryState() {
        CompoundIndexes indexes = ConversationControlEventDoc.class.getAnnotation(CompoundIndexes.class);
        List<String> definitions = java.util.Arrays.stream(indexes.value())
                .map(index -> index.def().replace(" ", ""))
                .toList();

        assertTrue(definitions.stream().anyMatch(definition ->
                definition.startsWith("{'cursorShard':1,'deliveryStateCode':1,'cursor':1")));
        assertTrue(definitions.stream().anyMatch(definition ->
                definition.startsWith("{'cursorShard':1,'deliveryStateCode':1,'claimExpiresAt':1")));
    }

    @Test
    void appendShouldRecoverWinnerOnConcurrentDuplicateKeyException() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        ConversationControlEventCursorDoc cursorDoc = new ConversationControlEventCursorDoc();
        cursorDoc.setCursor(42L);
        when(mongo.findById(anyString(), eq(ConversationControlEventCursorDoc.class))).thenReturn(cursorDoc);
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(),
                eq(ConversationControlEventCursorDoc.class))).thenReturn(cursorDoc);

        ConversationControlEventDoc winner = new ConversationControlEventDoc();
        winner.setId("read:u1:s:u1:u2:10");
        winner.setCursor(41L);
        winner.setCursorShard(ConversationControlEventRepositoryImpl.cursorShard("u1"));
        winner.setConversationId("s:u1:u2");
        winner.setTypeCode(ControlEventTypeEnum.READ_ADVANCED.getCode());
        winner.setTargetUserIds(List.of("u1"));
        winner.setPayload("{\"readSeq\":10}");
        winner.setDeliveryStateCode(ControlEventDeliveryStateEnum.PENDING.getCode());
        winner.setCreatedAt(java.time.Instant.now());
        winner.setExpiresAt(java.time.Instant.now().plusSeconds(60));

        when(mongo.findById("read:u1:s:u1:u2:10", ConversationControlEventDoc.class))
                .thenReturn(winner);
        when(mongo.insert(any(ConversationControlEventDoc.class)))
                .thenThrow(new DuplicateKeyException("concurrent eventId insert"));

        ConversationControlEventRepositoryImpl repository = new ConversationControlEventRepositoryImpl(mongo);
        ConversationControlEvent req = new ConversationControlEvent();
        req.setEventId("read:u1:s:u1:u2:10");
        req.setConversationId("s:u1:u2");
        req.setType(ControlEventTypeEnum.READ_ADVANCED);
        req.setTargetUserIds(List.of("u1"));
        req.setPayload("{\"readSeq\":10}");
        req.setExpiresAt(System.currentTimeMillis() + 60_000L);

        ConversationControlEvent saved = repository.append(req);
        assertEquals("read:u1:s:u1:u2:10", saved.getEventId());
        assertEquals(41L, saved.getCursor());
    }

    @Test
    void appendBatchShouldUseSingleUnorderedBulkInsert() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        org.springframework.data.mongodb.core.BulkOperations bulkOps =
                mock(org.springframework.data.mongodb.core.BulkOperations.class);
        when(mongo.bulkOps(org.springframework.data.mongodb.core.BulkOperations.BulkMode.UNORDERED,
                ConversationControlEventDoc.class)).thenReturn(bulkOps);
        when(bulkOps.insert(any(List.class))).thenReturn(bulkOps);
        ConversationControlEventCursorDoc cursorDoc = new ConversationControlEventCursorDoc();
        cursorDoc.setCursor(256L);
        when(mongo.findById(anyString(), eq(ConversationControlEventCursorDoc.class))).thenReturn(null);
        when(mongo.upsert(any(Query.class), any(Update.class), eq(ConversationControlEventCursorDoc.class)))
                .thenReturn(mock(UpdateResult.class));
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(),
                eq(ConversationControlEventCursorDoc.class))).thenReturn(cursorDoc);

        ConversationControlEventRepositoryImpl repository = new ConversationControlEventRepositoryImpl(mongo);
        List<String> target = usersInSameShard(1);
        ConversationControlEvent e1 = event(target);
        e1.setEventId("delivery:batch-1");
        ConversationControlEvent e2 = event(target);
        e2.setEventId("delivery:batch-2");

        List<ConversationControlEvent> saved = repository.appendBatch(List.of(e1, e2));

        assertEquals(2, saved.size());
        assertTrue(saved.get(1).getCursor() > saved.get(0).getCursor());
        org.mockito.Mockito.verify(bulkOps, org.mockito.Mockito.times(1)).insert(any(List.class));
        org.mockito.Mockito.verify(bulkOps, org.mockito.Mockito.times(1)).execute();
    }

    @SuppressWarnings("unchecked")
    private static ConversationControlEventDoc eventDoc(Document updateObject) {
        Document values = (Document) updateObject.get("$setOnInsert");
        ConversationControlEventDoc doc = new ConversationControlEventDoc();
        doc.setId(values.getString("_id"));
        doc.setCursor(((Number) values.get("cursor")).longValue());
        doc.setCursorShard(((Number) values.get("cursorShard")).intValue());
        doc.setConversationId(values.getString("conversationId"));
        doc.setTypeCode(((Number) values.get("typeCode")).intValue());
        doc.setTargetUserIds((List<String>) values.get("targetUserIds"));
        doc.setPayload(values.getString("payload"));
        doc.setDeliveryStateCode(((Number) values.get("deliveryStateCode")).intValue());
        doc.setDeliveryAttempt(((Number) values.get("deliveryAttempt")).intValue());
        doc.setCreatedAt((java.time.Instant) values.get("createdAt"));
        doc.setExpiresAt((java.time.Instant) values.get("expiresAt"));
        return doc;
    }

    private static ConversationControlEvent event(List<String> targets) {
        ConversationControlEvent event = new ConversationControlEvent();
        event.setConversationId("g:test");
        event.setType(ControlEventTypeEnum.MESSAGE_REVOKED);
        event.setTargetUserIds(targets);
        event.setPayload("{}");
        event.setExpiresAt(System.currentTimeMillis() + 60_000L);
        return event;
    }

    private static List<String> usersInSameShard(int count) {
        List<String> result = new ArrayList<>();
        int shard = ConversationControlEventRepositoryImpl.cursorShard("seed-user");
        for (int i = 0; result.size() < count; i++) {
            String user = "same-shard-" + i;
            if (ConversationControlEventRepositoryImpl.cursorShard(user) == shard) result.add(user);
        }
        return result;
    }

    private static List<String> usersInDifferentShards() {
        String first = "cross-shard-0";
        int shard = ConversationControlEventRepositoryImpl.cursorShard(first);
        for (int i = 1; ; i++) {
            String candidate = "cross-shard-" + i;
            if (ConversationControlEventRepositoryImpl.cursorShard(candidate) != shard) {
                return List.of(first, candidate);
            }
        }
    }
}
