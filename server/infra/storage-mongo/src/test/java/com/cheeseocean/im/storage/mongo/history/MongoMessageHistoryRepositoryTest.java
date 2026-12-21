package com.cheeseocean.im.storage.mongo.history;

import com.cheeseocean.im.common.api.dto.conversation.MemberVersionRange;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.MessageStatus;
import com.cheeseocean.im.common.api.event.HistoryEvent;
import com.cheeseocean.im.common.core.history.HistoryIdentityConflictException;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageMutation;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.cheeseocean.im.storage.mongo.history.document.MessageBlockDoc;
import com.cheeseocean.im.storage.mongo.history.document.MessageIdMappingDoc;
import com.cheeseocean.im.storage.mongo.history.document.MessageMutationDoc;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.MongoBulkWriteException;
import com.mongodb.ServerAddress;
import com.mongodb.bulk.BulkWriteError;
import com.mongodb.bulk.BulkWriteResult;
import org.bson.BsonDocument;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.BulkOperationException;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class MongoMessageHistoryRepositoryTest {

    @Test
    void concurrentMutationUpsertShouldConvergeToExistingDocument() {
        MongoTemplate mongoTemplate = mock(MongoTemplate.class);
        MongoMessageHistoryRepository repository =
                new MongoMessageHistoryRepository(mongoTemplate, new ObjectMapper());
        MessageMutation mutation = new MessageMutation();
        mutation.setId("server-1:REVOKED");

        MessageMutationDoc existing = new MessageMutationDoc();
        existing.setId(mutation.getId());
        existing.setServerMsgId("server-1");
        existing.setConversationId("s:u1:u2");
        when(mongoTemplate.findAndModify(
                any(Query.class),
                any(Update.class),
                any(FindAndModifyOptions.class),
                eq(MessageMutationDoc.class)))
                .thenThrow(new DuplicateKeyException("concurrent upsert"));
        when(mongoTemplate.findById(mutation.getId(), MessageMutationDoc.class))
                .thenReturn(existing);

        MessageMutation result = repository.upsertMutation(mutation);

        assertThat(result).isNotNull();
        assertThat(result.getId()).isEqualTo(mutation.getId());
        assertThat(result.getConversationId()).isEqualTo("s:u1:u2");
    }

    @Test
    void mappingIdShouldIsolateDifferentSendersWithSameClientMsgIdAndColonValues() {
        String senderA = MongoMessageHistoryRepository.mappingId("g:crew", "u1", "c-1");
        String senderB = MongoMessageHistoryRepository.mappingId("g:crew", "u2", "c-1");
        String colonLeft = MongoMessageHistoryRepository.mappingId("g:crew", "a:b", "c");
        String colonRight = MongoMessageHistoryRepository.mappingId("g:crew", "a", "b:c");

        assertThat(senderA).isEqualTo("g:crew:u1:c-1");
        assertThat(senderB).isEqualTo("g:crew:u2:c-1");
        assertThat(senderA).isNotEqualTo(senderB);
        assertThat(colonLeft).isNotEqualTo(colonRight);
    }

    @Test
    void persistShouldWriteBlocksBeforeMappingsAndSkipMappingsWhenBlocksFail() {
        MongoTemplate mongoTemplate = mock(MongoTemplate.class);
        BulkOperations blockBulk = mock(BulkOperations.class);
        BulkOperations mappingBulk = mock(BulkOperations.class);
        when(mongoTemplate.bulkOps(BulkOperations.BulkMode.UNORDERED, MessageBlockDoc.class)).thenReturn(blockBulk);
        when(mongoTemplate.bulkOps(BulkOperations.BulkMode.UNORDERED, MessageIdMappingDoc.class)).thenReturn(mappingBulk);

        MongoMessageHistoryRepository repository =
                new MongoMessageHistoryRepository(mongoTemplate, new ObjectMapper());
        HistoryEvent event = historyEvent("g:crew", List.of(
                message("u1", "c-dup", "srv-1", 1L),
                message("u2", "c-dup", "srv-2", 2L)));

        repository.persist(event);

        InOrder order = inOrder(blockBulk, mappingBulk);
        order.verify(blockBulk).execute();
        order.verify(mappingBulk).execute();

        ArgumentCaptor<Update> mappingUpdates = ArgumentCaptor.forClass(Update.class);
        verify(mappingBulk, Mockito.times(2)).upsert(any(Query.class), mappingUpdates.capture());
        for (Update update : mappingUpdates.getAllValues()) {
            assertThat(update.getUpdateObject().containsKey("$setOnInsert")).isTrue();
            assertThat(update.getUpdateObject().containsKey("$set")).isFalse();
        }

        // Block failure must not execute mappings (no phantom mappings).
        BulkOperations failingBlocks = mock(BulkOperations.class);
        BulkOperations untouchedMappings = mock(BulkOperations.class);
        when(mongoTemplate.bulkOps(BulkOperations.BulkMode.UNORDERED, MessageBlockDoc.class))
                .thenReturn(failingBlocks);
        when(mongoTemplate.bulkOps(BulkOperations.BulkMode.UNORDERED, MessageIdMappingDoc.class))
                .thenReturn(untouchedMappings);
        when(failingBlocks.execute()).thenThrow(new IllegalStateException("block write failed"));

        assertThatThrownBy(() -> repository.persist(event))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("block write failed");
        verify(untouchedMappings, never()).execute();
    }

    @Test
    void persistBatchShouldMergeMultipleConversationsAndSameBlockIntoSingleBulkRoundtrip() {
        MongoTemplate mongoTemplate = mock(MongoTemplate.class);
        BulkOperations blockBulk = mock(BulkOperations.class);
        BulkOperations mappingBulk = mock(BulkOperations.class);
        when(mongoTemplate.bulkOps(BulkOperations.BulkMode.UNORDERED, MessageBlockDoc.class)).thenReturn(blockBulk);
        when(mongoTemplate.bulkOps(BulkOperations.BulkMode.UNORDERED, MessageIdMappingDoc.class)).thenReturn(mappingBulk);

        MongoMessageHistoryRepository repository =
                new MongoMessageHistoryRepository(mongoTemplate, new ObjectMapper());
        HistoryEvent convA1 = historyEvent("s:u1:u2", List.of(message("u1", "c-1", "srv-1", 1L)));
        HistoryEvent convA2 = historyEvent("s:u1:u2", List.of(message("u2", "c-2", "srv-2", 2L)));
        HistoryEvent convB = historyEvent("s:u3:u4", List.of(message("u3", "c-3", "srv-3", 1L)));

        repository.persistBatch(List.of(convA1, convA2, convB));

        InOrder order = inOrder(blockBulk, mappingBulk);
        order.verify(blockBulk).execute();
        order.verify(mappingBulk).execute();
        // s:u1:u2 的两条消息落在同一 blockNo=0 应合并为 1 条 upsert；加上 s:u3:u4 共 2 条 block upsert。
        verify(blockBulk, Mockito.times(2)).upsert(any(Query.class), any(Update.class));
        verify(mappingBulk, Mockito.times(3)).upsert(any(Query.class), any(Update.class));
    }

    @Test
    void persistShouldConvergeDuplicateKeyRaceWhenStoredMappingMatchesAndThrowOnConflict() {
        MongoTemplate mongoTemplate = mock(MongoTemplate.class);
        BulkOperations blockBulk = mock(BulkOperations.class);
        BulkOperations mappingBulk = mock(BulkOperations.class);
        when(mongoTemplate.bulkOps(BulkOperations.BulkMode.UNORDERED, MessageBlockDoc.class)).thenReturn(blockBulk);
        when(mongoTemplate.bulkOps(BulkOperations.BulkMode.UNORDERED, MessageIdMappingDoc.class)).thenReturn(mappingBulk);
        BulkOperationException duplicateOnly = new BulkOperationException(
                "E11000",
                new MongoBulkWriteException(
                        BulkWriteResult.acknowledged(0, 0, 0, 0, List.of(), List.of()),
                        List.of(new BulkWriteError(11000, "dup", new BsonDocument(), 0)),
                        null,
                        new ServerAddress(),
                        Set.of()));
        when(mappingBulk.execute()).thenThrow(duplicateOnly);

        MessageIdMappingDoc stored = new MessageIdMappingDoc();
        stored.setId("g:crew:u1:c-1");
        stored.setConversationId("g:crew");
        stored.setSenderId("u1");
        stored.setClientMsgId("c-1");
        stored.setServerMsgId("srv-1");
        stored.setSeq(1L);
        when(mongoTemplate.findOne(any(Query.class), eq(MessageIdMappingDoc.class))).thenReturn(stored);

        MongoMessageHistoryRepository repository =
                new MongoMessageHistoryRepository(mongoTemplate, new ObjectMapper());
        repository.persist(historyEvent("g:crew", List.of(message("u1", "c-1", "srv-1", 1L))));

        // Conflicting serverMsgId must still fail with deterministic HistoryIdentityConflictException.
        stored.setServerMsgId("srv-other");
        assertThatThrownBy(() -> repository.persist(historyEvent("g:crew", List.of(message("u1", "c-1", "srv-1", 1L)))))
                .isInstanceOf(HistoryIdentityConflictException.class)
                .hasCauseInstanceOf(BulkOperationException.class);
    }

    @Test
    void findMappingByClientMessageIdShouldFallbackToSenderScopedQueryForLegacyDocs() {
        MongoTemplate mongoTemplate = mock(MongoTemplate.class);
        MongoMessageHistoryRepository repository =
                new MongoMessageHistoryRepository(mongoTemplate, new ObjectMapper());
        when(mongoTemplate.findById("g:crew:u1:c-1", MessageIdMappingDoc.class)).thenReturn(null);
        MessageIdMappingDoc legacy = new MessageIdMappingDoc();
        legacy.setId("g:crew:c-1");
        legacy.setConversationId("g:crew");
        legacy.setSenderId("u1");
        legacy.setClientMsgId("c-1");
        legacy.setServerMsgId("srv-legacy");
        legacy.setSeq(5L);
        when(mongoTemplate.findOne(any(Query.class), eq(MessageIdMappingDoc.class))).thenReturn(legacy);

        MessageIdMapping found = repository.findMappingByClientMessageId("g:crew", "u1", "c-1");

        assertThat(found).isNotNull();
        assertThat(found.getServerMsgId()).isEqualTo("srv-legacy");
        assertThat(found.getSeq()).isEqualTo(5L);
    }

    @Test
    void findMessagesBySeqRangeShouldBoundBlockScansAndPaginateSparseRanges() {
        MongoTemplate mongoTemplate = mock(MongoTemplate.class);
        MongoMessageHistoryRepository repository =
                new MongoMessageHistoryRepository(mongoTemplate, new ObjectMapper());
        List<MessageBlockDoc> allBlocks = new ArrayList<>();
        for (long b = 0; b < 20; b++) {
            allBlocks.add(blockDoc("s:u1:u2", b, List.of()));
        }
        allBlocks.add(blockDoc("s:u1:u2", 22L, List.of(
                slot(2201L, "u2", true, MessageStatus.ACCEPTED),
                slot(2205L, "u2", true, MessageStatus.ACCEPTED))));
        allBlocks.add(blockDoc("s:u1:u2", 45L, List.of(
                slot(4501L, "u2", true, MessageStatus.ACCEPTED))));

        when(mongoTemplate.find(any(Query.class), eq(MessageBlockDoc.class))).thenAnswer(inv -> {
            Query query = inv.getArgument(0);
            Document doc = query.getQueryObject();
            Document range = (Document) doc.get("blockNo");
            long gte = ((Number) range.get("$gte")).longValue();
            long lte = ((Number) range.get("$lte")).longValue();
            int limit = query.getLimit();
            return allBlocks.stream()
                    .filter(b -> b.getBlockNo() >= gte && b.getBlockNo() <= lte)
                    .limit(limit > 0 ? limit : Long.MAX_VALUE)
                    .toList();
        });

        List<Long> collected = new ArrayList<>();
        long cursor = 1L;
        long targetEnd = 1_000_000L;
        int pages = 0;
        boolean sawEmptyNonCompleted = false;
        while (cursor <= targetEnd) {
            MessageHistoryRepository.MessageRangeSlice slice =
                    repository.findMessagesBySeqRange("s:u1:u2", cursor, targetEnd, 50);
            pages++;
            assertThat(slice.scannedUnits()).isLessThanOrEqualTo(MongoMessageHistoryRepository.MAX_RANGE_SCAN_BLOCKS);
            slice.messages().stream().map(MessageSlot::getSeq).forEach(collected::add);
            if (slice.completed()) {
                assertThat(slice.coveredEndSeq()).isEqualTo(targetEnd);
                break;
            }
            if (slice.messages().isEmpty()) {
                sawEmptyNonCompleted = true;
            }
            assertThat(slice.coveredEndSeq()).isGreaterThanOrEqualTo(cursor);
            cursor = slice.coveredEndSeq() + 1L;
            assertThat(pages).isLessThan(10);
        }

        assertThat(sawEmptyNonCompleted).isTrue();
        assertThat(collected).containsExactly(2201L, 2205L, 4501L);
    }

    @Test
    void findMessagesBySeqRangeShouldStopAtLimitWithIncompleteFlag() {
        MongoTemplate mongoTemplate = mock(MongoTemplate.class);
        MongoMessageHistoryRepository repository =
                new MongoMessageHistoryRepository(mongoTemplate, new ObjectMapper());
        MessageBlockDoc b0 = blockDoc("s:u1:u2", 0L, List.of(
                slot(1L, "u2", true, MessageStatus.ACCEPTED),
                slot(2L, "u2", true, MessageStatus.ACCEPTED),
                slot(3L, "u2", true, MessageStatus.ACCEPTED)));
        when(mongoTemplate.find(any(Query.class), eq(MessageBlockDoc.class))).thenReturn(List.of(b0));

        MessageHistoryRepository.MessageRangeSlice slice =
                repository.findMessagesBySeqRange("s:u1:u2", 1L, 100L, 2);

        assertThat(slice.completed()).isFalse();
        assertThat(slice.coveredEndSeq()).isEqualTo(2L);
        assertThat(slice.messages()).extracting(MessageSlot::getSeq).containsExactly(1L, 2L);
    }

    @Test
    void findRecentMessagesShouldCountNonNullSlotsInsteadOfNullPaddedListSize() {
        MongoTemplate mongoTemplate = mock(MongoTemplate.class);
        MongoMessageHistoryRepository repository =
                new MongoMessageHistoryRepository(mongoTemplate, new ObjectMapper());
        MessageBlockDoc sparseLatest = new MessageBlockDoc();
        sparseLatest.setConversationId("s:u1:u2");
        sparseLatest.setBlockNo(1L);
        List<MessageSlot> padded = new ArrayList<>();
        for (int i = 0; i < 99; i++) {
            padded.add(null);
        }
        padded.add(slot(200L, "u2", true, MessageStatus.ACCEPTED));
        sparseLatest.setMessages(padded);
        MessageBlockDoc older = blockDoc("s:u1:u2", 0L, List.of(
                slot(1L, "u2", true, MessageStatus.ACCEPTED),
                slot(2L, "u2", true, MessageStatus.ACCEPTED)));

        when(mongoTemplate.findOne(any(Query.class), eq(MessageBlockDoc.class))).thenReturn(sparseLatest);
        when(mongoTemplate.find(any(Query.class), eq(MessageBlockDoc.class)))
                .thenReturn(List.of(sparseLatest))
                .thenReturn(List.of(older));

        List<MessageSlot> recent = repository.findRecentMessages("s:u1:u2", 2);

        assertThat(recent).extracting(MessageSlot::getSeq).containsExactly(200L, 2L);
    }

    @Test
    void countUnreadMessagesShouldExcludeSelfNoUnreadAndRevokedMessages() {
        MongoTemplate mongoTemplate = mock(MongoTemplate.class);
        MongoMessageHistoryRepository repository =
                new MongoMessageHistoryRepository(mongoTemplate, new ObjectMapper());
        MessageBlockDoc block = blockDoc("g:crew", 0L, List.of(
                slot(1L, "u2", true, MessageStatus.ACCEPTED),   // <= afterSeq (excluded)
                slot(2L, "u1", true, MessageStatus.ACCEPTED),   // self (excluded)
                slot(3L, "u2", false, MessageStatus.ACCEPTED),  // needUnreadCount=false (excluded)
                slot(5L, "u2", true, MessageStatus.REVOKED),    // slot revoked (excluded; seq 4 is a hole)
                slot(6L, "u3", true, MessageStatus.ACCEPTED),   // revoked via mutation overlay (excluded)
                slot(7L, "u3", true, MessageStatus.ACCEPTED),   // counted (1)
                slot(9L, "u4", true, MessageStatus.ACCEPTED),   // counted (2; seq 8 is a hole)
                slot(11L, "u4", true, MessageStatus.ACCEPTED)   // > upToSeq (excluded)
        ));
        MessageMutationDoc revokedOverlay = new MessageMutationDoc();
        revokedOverlay.setId("srv-6:REVOKED");
        revokedOverlay.setServerMsgId("srv-6");
        when(mongoTemplate.find(any(Query.class), eq(MessageBlockDoc.class))).thenReturn(List.of(block));
        when(mongoTemplate.find(any(Query.class), eq(MessageMutationDoc.class))).thenReturn(List.of(revokedOverlay));

        long unread = repository.countUnreadMessages("g:crew", "u1", 1L, 10L);

        assertThat(unread).isEqualTo(2L);
    }

    @Test
    void versionRangesAndMinSeqShouldFilterRecentRangeUnreadAndMaxPersistedSeq() {
        MongoTemplate mongoTemplate = mock(MongoTemplate.class);
        MongoMessageHistoryRepository repository =
                new MongoMessageHistoryRepository(mongoTemplate, new ObjectMapper());
        MessageSlot s10 = slot(10L, "u2", true, MessageStatus.ACCEPTED);
        s10.setMembershipVersion(1L);
        MessageSlot s20 = slot(20L, "u2", true, MessageStatus.ACCEPTED);
        s20.setMembershipVersion(2L);
        MessageSlot s30 = slot(30L, "u2", true, MessageStatus.ACCEPTED);
        s30.setMembershipVersion(3L);
        MessageSlot s40 = slot(40L, "u2", true, MessageStatus.ACCEPTED);
        s40.setMembershipVersion(4L);
        MessageBlockDoc block = blockDoc("g:super", 0L, List.of(s10, s20, s30, s40));

        when(mongoTemplate.findOne(any(Query.class), eq(MessageBlockDoc.class))).thenReturn(block);
        when(mongoTemplate.find(any(Query.class), eq(MessageBlockDoc.class))).thenReturn(List.of(block));
        when(mongoTemplate.find(any(Query.class), eq(MessageMutationDoc.class))).thenReturn(List.of());

        List<MemberVersionRange> ranges = List.of(
                new MemberVersionRange(1L, 2L),
                new MemberVersionRange(4L, Long.MAX_VALUE));

        assertThat(repository.findRecentMessages("g:super", 10, 15L, ranges))
                .extracting(MessageSlot::getSeq)
                .containsExactly(40L);
        assertThat(repository.findMessagesBySeqRange("g:super", 1L, 50L, 10, ranges).messages())
                .extracting(MessageSlot::getSeq)
                .containsExactly(10L, 40L);
        assertThat(repository.countUnreadMessages("g:super", "u1", 10L, 50L, ranges))
                .isEqualTo(1L);
        assertThat(repository.findMaxPersistedSeq("g:super", List.of(new MemberVersionRange(1L, 3L))))
                .isEqualTo(20L);
        assertThat(repository.findMaxPersistedSeq("g:super", List.of()))
                .isEqualTo(0L);
    }

    private static HistoryEvent historyEvent(String conversationId, List<Message> messages) {
        HistoryEvent event = new HistoryEvent();
        event.setConversationId(conversationId);
        event.setBeginSeq(messages.get(0).getSeq());
        event.setEndSeq(messages.get(messages.size() - 1).getSeq());
        event.setMessages(messages);
        return event;
    }

    private static Message message(String senderId, String clientMsgId, String serverMsgId, long seq) {
        Message message = new Message();
        message.setSenderId(senderId);
        message.setGroupId("crew");
        message.setClientMsgId(clientMsgId);
        message.setServerMsgId(serverMsgId);
        message.setSeq(seq);
        message.setChatType(ChatType.GROUP);
        message.setContentType(ContentType.TEXT);
        message.setContent("hi".getBytes());
        message.setSendTime(1_000L + seq);
        MessageOptions options = new MessageOptions();
        options.setNeedUnreadCount(true);
        message.setOptions(options);
        return message;
    }

    private static MessageBlockDoc blockDoc(String conversationId, long blockNo, List<MessageSlot> slots) {
        MessageBlockDoc doc = new MessageBlockDoc();
        doc.setConversationId(conversationId);
        doc.setBlockNo(blockNo);
        doc.setStartSeq(blockNo * 100L + 1L);
        doc.setEndSeq((blockNo + 1L) * 100L);
        doc.setMessages(slots);
        return doc;
    }

    private static MessageSlot slot(long seq, String senderId, boolean needUnreadCount, MessageStatus status) {
        MessageSlot slot = new MessageSlot();
        slot.setSeq(seq);
        slot.setServerMsgId("srv-" + seq);
        slot.setSenderId(senderId);
        slot.setStatus(status.getCode());
        MessageOptions options = new MessageOptions();
        options.setNeedUnreadCount(needUnreadCount);
        slot.setOptions(options);
        return slot;
    }
}

