package com.cheeseocean.im.storage.mongo.history;

import com.cheeseocean.im.common.api.dto.conversation.MemberVersionRange;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.MessageStatus;
import com.cheeseocean.im.common.core.history.HistoryCommitInput;
import com.cheeseocean.im.common.core.history.HistoryCommitResult;
import com.cheeseocean.im.common.core.history.HistoryCommitStatus;
import com.cheeseocean.im.common.core.history.HistoryIdentityConflictException;
import com.cheeseocean.im.common.core.history.HistoryIntegrityException;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.AttachmentMetadata;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageMutation;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.cheeseocean.im.common.core.send.MessageSendFingerprint;
import com.cheeseocean.im.common.core.store.sequence.conversation.ConversationSeqAllocator;
import com.cheeseocean.im.storage.mongo.business.document.conversation.ConversationSequenceDoc;
import com.cheeseocean.im.storage.mongo.history.document.AttachmentMetadataDoc;
import com.cheeseocean.im.storage.mongo.history.document.MessageBlockDoc;
import com.cheeseocean.im.storage.mongo.history.document.MessageIdMappingDoc;
import com.cheeseocean.im.storage.mongo.history.document.MessageMutationDoc;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.MongoException;
import com.mongodb.bulk.BulkWriteResult;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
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
    void commitBatchShouldFailFastWhenTransactionOperationsIsMissing() {
        MongoTemplate mongoTemplate = mock(MongoTemplate.class);
        MongoMessageHistoryRepository repository =
                new MongoMessageHistoryRepository(mongoTemplate, new ObjectMapper());
        HistoryCommitInput input = commitInput(0, "s:u1:u2", "u1", "u2", null, "c-1", "hi", 0L);

        assertThatThrownBy(() -> repository.commitBatch(List.of(input)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("replica-set multi-document transactions");
        verifyNoInteractions(mongoTemplate);
    }

    @Test
    void commitBatchShouldRejectReplayOnlyWhenMappingIsMissingWithoutAllocatingSequence() {
        InMemoryMongoHarness harness = new InMemoryMongoHarness();
        MongoMessageHistoryRepository repository = harness.repository();
        HistoryCommitInput input = replayOnlyInput(
                commitInput(7, "s:u1:u2", "u1", "u2", null, "c-replay", "hello", 0L));

        assertThatThrownBy(() -> repository.commitBatch(List.of(input)))
                .isInstanceOf(HistoryIdentityConflictException.class)
                .satisfies(ex -> assertThat(((HistoryIdentityConflictException) ex).getOriginalIndex()).isEqualTo(7));
        assertThat(harness.mappings).isEmpty();
        assertThat(harness.sequences).isEmpty();
    }

    @Test
    void commitBatchShouldRejectNewGroupMessageWithoutMembershipVersion() {
        InMemoryMongoHarness harness = new InMemoryMongoHarness();
        MongoMessageHistoryRepository repository = harness.repository();
        Message groupMessage = rawMessage("u1", null, "crew", "c-group-no-version", ContentType.TEXT, "hello");

        assertThatThrownBy(() -> repository.commitBatch(List.of(
                commitInput(3, "g:crew", groupMessage, 0L))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("positive membership version");
        assertThat(harness.mappings).isEmpty();
        assertThat(harness.sequences).isEmpty();
    }

    @Test
    void commitBatchShouldLockConversationsSortedAllocateSeqsAndPersistBlocksMappingsAndAttachments() {
        // 注意：此处使用内存状态快照替身与 mock TransactionOperations，仅验证状态机与契约，
        // 不能证明真实 MongoDB 副本集多文档事务语义（真实副本集事务需在 T 阶段单独验证）。
        InMemoryMongoHarness harness = new InMemoryMongoHarness();
        MongoMessageHistoryRepository repository = harness.repository();

        Message img = rawMessage("u3", null, "crew", "c-img", ContentType.IMAGE,
                "{\"attachmentId\":\"att-1\",\"url\":\"https://cdn/1.png\"}");
        img.setChatType(ChatType.GROUP);
        List<HistoryCommitInput> inputs = List.of(
                commitInput(0, "s:u3:u4", "u3", "u4", null, "c-b1", "b1", 0L),
                commitInput(1, "g:crew", img, 7L),
                commitInput(2, "s:u1:u2", "u1", "u2", null, "c-a1", "a1", 0L),
                commitInput(3, "s:u3:u4", "u4", "u3", null, "c-b2", "b2", 0L));

        List<HistoryCommitResult> results = repository.commitBatch(inputs);

        assertThat(results).hasSize(4);
        assertThat(harness.lockedSequenceOrder).containsExactly("g:crew", "s:u1:u2", "s:u3:u4");
        assertThat(results).extracting(HistoryCommitResult::originalIndex).containsExactly(0, 1, 2, 3);
        assertThat(results).extracting(HistoryCommitResult::seq).containsExactly(1L, 1L, 1L, 2L);
        assertThat(results).extracting(HistoryCommitResult::status)
                .containsOnly(HistoryCommitStatus.NEWLY_COMMITTED);
        assertThat(results.get(1).membershipVersion()).isEqualTo(7L);
        assertThat(results.get(1).snapshot().getMembershipVersion()).isEqualTo(7L);

        assertThat(repository.findCommittedMaxSeq("s:u3:u4")).isEqualTo(2L);
        assertThat(repository.findCommittedMaxSeq("g:crew")).isEqualTo(1L);
        assertThat(repository.findCommittedMaxSeqBatch(List.of("s:u3:u4", "g:crew", "s:missing")))
                .containsOnly(Map.entry("s:u3:u4", 2L), Map.entry("g:crew", 1L));

        AttachmentMetadata attachment = repository.findAttachmentMetadata("att-1");
        assertThat(attachment).isNotNull();
        assertThat(attachment.getConversationId()).isEqualTo("g:crew");
        assertThat(attachment.getSeq()).isEqualTo(1L);

        MessageIdMapping mapping = repository.findMappingByClientMessageId("g:crew", "u3", "c-img");
        assertThat(mapping).isNotNull();
        assertThat(mapping.getPayloadFingerprint()).isEqualTo(inputs.get(1).payloadFingerprint());
    }

    @Test
    void commitBatchShouldHandleCrossBlockBoundariesAndDeduplicateInBatchAndReplays() {
        InMemoryMongoHarness harness = new InMemoryMongoHarness();
        harness.seedSequence("s:u1:u2", 99L, 0L);
        MongoMessageHistoryRepository repository = harness.repository();

        HistoryCommitInput first = commitInput(0, "s:u1:u2", "u1", "u2", null, "c-100", "m100", 0L);
        HistoryCommitInput dupInBatch = commitInput(1, "s:u1:u2", "u1", "u2", null, "c-100", "m100", 0L);
        HistoryCommitInput second = commitInput(2, "s:u1:u2", "u2", "u1", null, "c-101", "m101", 0L);
        HistoryCommitInput third = commitInput(3, "s:u1:u2", "u1", "u2", null, "c-102", "m102", 0L);

        List<HistoryCommitResult> committed = repository.commitBatch(List.of(first, dupInBatch, second, third));

        assertThat(committed).extracting(HistoryCommitResult::seq).containsExactly(100L, 100L, 101L, 102L);
        assertThat(committed).extracting(HistoryCommitResult::status).containsExactly(
                HistoryCommitStatus.NEWLY_COMMITTED,
                HistoryCommitStatus.REPLAYED_EXISTING,
                HistoryCommitStatus.NEWLY_COMMITTED,
                HistoryCommitStatus.NEWLY_COMMITTED);
        assertThat(committed.get(1).serverMsgId()).isEqualTo(committed.get(0).serverMsgId());
        assertThat(repository.findCommittedMaxSeq("s:u1:u2")).isEqualTo(102L);

        // 跨 block 边界（block 0: 100, block 1: 101, 102）应可完整读回。
        assertThat(repository.findSlot("s:u1:u2", 100L)).isNotNull();
        assertThat(repository.findSlot("s:u1:u2", 101L)).isNotNull();
        assertThat(repository.findSlot("s:u1:u2", 102L)).isNotNull();
        assertThat(repository.findMessagesBySeqRange("s:u1:u2", 100L, 102L, 10).messages())
                .extracting(MessageSlot::getSeq)
                .containsExactly(100L, 101L, 102L);

        // 整批重放（即使候选 membershipVersion 变化）必须保持原 seq、serverMsgId 与快照。
        HistoryCommitInput replayWithNewCandidate = commitInput(
                0, "s:u1:u2", "u1", "u2", null, "c-100", "m100", 99L);
        List<HistoryCommitResult> replayed = repository.commitBatch(List.of(replayWithNewCandidate));
        assertThat(replayed).hasSize(1);
        assertThat(replayed.get(0).status()).isEqualTo(HistoryCommitStatus.REPLAYED_EXISTING);
        assertThat(replayed.get(0).seq()).isEqualTo(100L);
        assertThat(replayed.get(0).membershipVersion()).isEqualTo(0L);
        assertThat(repository.findCommittedMaxSeq("s:u1:u2")).isEqualTo(102L);
    }

    @Test
    void commitBatchShouldRollbackOnIdentityConflictAndIntegrityExceptionWithOriginalIndex() {
        InMemoryMongoHarness harness = new InMemoryMongoHarness();
        MongoMessageHistoryRepository repository = harness.repository();

        HistoryCommitInput seed = commitInput(0, "g:crew", "u1", null, "crew", "c-1", "original", 3L);
        repository.commitBatch(List.of(seed));

        // 1. 批内同身份但不同指纹：抛出携带首个冲突 originalIndex 的 HistoryIdentityConflictException，且不写库。
        HistoryCommitInput batchHealthy = commitInput(0, "g:crew", "u2", null, "crew", "c-2", "healthy", 3L);
        HistoryCommitInput batchFirst = commitInput(1, "g:crew", "u3", null, "crew", "c-3", "payload-a", 3L);
        HistoryCommitInput batchConflict = commitInput(4, "g:crew", "u3", null, "crew", "c-3", "payload-b", 3L);
        assertThatThrownBy(() -> repository.commitBatch(List.of(batchHealthy, batchFirst, batchConflict)))
                .isInstanceOf(HistoryIdentityConflictException.class)
                .satisfies(ex -> assertThat(((HistoryIdentityConflictException) ex).getOriginalIndex())
                        .isEqualTo(4));
        assertThat(repository.findCommittedMaxSeq("g:crew")).isEqualTo(1L);

        // 2. 与库内既有映射指纹冲突：整批回滚（前置新消息 c-2 不得落库或推进 maxSeq）。
        HistoryCommitInput dbHealthy = commitInput(2, "g:crew", "u2", null, "crew", "c-2", "healthy", 3L);
        HistoryCommitInput dbConflict = commitInput(5, "g:crew", "u1", null, "crew", "c-1", "tampered", 3L);
        assertThatThrownBy(() -> repository.commitBatch(List.of(dbHealthy, dbConflict)))
                .isInstanceOf(HistoryIdentityConflictException.class)
                .satisfies(ex -> assertThat(((HistoryIdentityConflictException) ex).getOriginalIndex())
                        .isEqualTo(5));
        assertThat(repository.findCommittedMaxSeq("g:crew")).isEqualTo(1L);
        assertThat(repository.findSlot("g:crew", 2L)).isNull();
        assertThat(repository.findMappingByClientMessageId("g:crew", "u2", "c-2")).isNull();

        // 3. 映射存在但槽位缺失且无保留期证明：抛出 HistoryIntegrityException，严禁重分号。
        harness.removeBlock("g:crew", 0L);
        HistoryCommitInput missingSlotReplay = commitInput(6, "g:crew", "u1", null, "crew", "c-1", "original", 3L);
        assertThatThrownBy(() -> repository.commitBatch(List.of(dbHealthy, missingSlotReplay)))
                .isInstanceOf(HistoryIntegrityException.class)
                .satisfies(ex -> assertThat(((HistoryIntegrityException) ex).getOriginalIndex())
                        .isEqualTo(6));
        assertThat(repository.findCommittedMaxSeq("g:crew")).isEqualTo(1L);
        assertThat(repository.findSlot("g:crew", 2L)).isNull();
    }

    @Test
    void commitBatchShouldRetryWriteConflictAndPropagateTechnicalErrorWhenBudgetExhausted() {
        InMemoryMongoHarness harness = new InMemoryMongoHarness();
        harness.transientFailuresRemaining.set(2);
        MongoMessageHistoryRepository repository = harness.repository();

        HistoryCommitInput input = commitInput(0, "s:u1:u2", "u1", "u2", null, "c-retry", "hello", 0L);
        List<HistoryCommitResult> results = repository.commitBatch(List.of(input));

        assertThat(harness.transactionAttempts.get()).isEqualTo(3);
        assertThat(results).hasSize(1);
        assertThat(results.get(0).seq()).isEqualTo(1L);
        assertThat(repository.findCommittedMaxSeq("s:u1:u2")).isEqualTo(1L);

        // 超过重试上限时必须原样抛出技术异常，不能包装为 HistoryIdentityConflictException。
        harness.transactionAttempts.set(0);
        harness.transientFailuresRemaining.set(10);
        HistoryCommitInput exhaustedInput = commitInput(0, "s:u1:u2", "u1", "u2", null, "c-fail", "fail", 0L);
        assertThatThrownBy(() -> repository.commitBatch(List.of(exhaustedInput)))
                .isInstanceOf(MongoException.class);
        assertThat(harness.transactionAttempts.get()).isEqualTo(5);
        assertThat(repository.findCommittedMaxSeq("s:u1:u2")).isEqualTo(1L);
    }

    @Test
    void commitBatchShouldReportRevokedAndProvablyExpiredReplaysWithoutReallocatingSeq() {
        InMemoryMongoHarness harness = new InMemoryMongoHarness();
        long retentionMillis = 7L * 24 * 60 * 60 * 1000L;
        MongoMessageHistoryRepository repository = harness.repository(retentionMillis);

        HistoryCommitInput revokedInput = commitInput(0, "g:crew", "u1", null, "crew", "c-rev", "to-revoke", 2L);
        HistoryCommitInput expiredInput = commitInput(1, "g:crew", "u2", null, "crew", "c-exp", "to-expire", 2L);
        List<HistoryCommitResult> initial = repository.commitBatch(List.of(revokedInput, expiredInput));
        String revokedServerMsgId = initial.get(0).serverMsgId();

        MessageMutation mutation = new MessageMutation();
        mutation.setId(revokedServerMsgId + ":REVOKED");
        mutation.setServerMsgId(revokedServerMsgId);
        mutation.setConversationId("g:crew");
        repository.upsertMutation(mutation);

        // 模拟 c-exp 的历史块已被保留期清理且 mapping 创建时间早于 retentionMillis。
        harness.ageMappingCreatedAt("g:crew:u2:c-exp", Instant.now().minusMillis(retentionMillis + 60_000L));
        harness.removeSlot("g:crew", initial.get(1).seq());

        List<HistoryCommitResult> replayed = repository.commitBatch(List.of(revokedInput, expiredInput));

        assertThat(replayed.get(0).status()).isEqualTo(HistoryCommitStatus.REPLAYED_REVOKED);
        assertThat(replayed.get(0).seq()).isEqualTo(1L);
        assertThat(replayed.get(0).snapshot()).isNotNull();

        assertThat(replayed.get(1).status()).isEqualTo(HistoryCommitStatus.REPLAYED_EXPIRED);
        assertThat(replayed.get(1).seq()).isEqualTo(2L);
        assertThat(replayed.get(1).snapshot()).isNull();
        assertThat(repository.findCommittedMaxSeq("g:crew")).isEqualTo(2L);

        // minSeq 读取与写入直接走 conversation_sequence。
        repository.setMinSeq("g:crew", 1L);
        assertThat(repository.findMinSeq("g:crew")).isEqualTo(1L);
    }

    @Test
    void findMappingByClientMessageIdShouldQueryOnlyByCompositeIdWithoutFallback() {
        MongoTemplate mongoTemplate = mock(MongoTemplate.class);
        MongoMessageHistoryRepository repository =
                new MongoMessageHistoryRepository(mongoTemplate, new ObjectMapper());
        when(mongoTemplate.findOne(any(Query.class), eq(MessageIdMappingDoc.class))).thenReturn(null);

        MessageIdMapping found = repository.findMappingByClientMessageId("g:crew", "u1", "c-1");

        assertThat(found).isNull();
        verify(mongoTemplate, times(1)).findOne(any(Query.class), eq(MessageIdMappingDoc.class));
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
        assertThat(repository.findRecentMessages("g:super", 10, 0L, null))
                .extracting(MessageSlot::getSeq)
                .containsExactly(40L, 30L, 20L, 10L);
        assertThat(repository.findRecentMessages("g:super", 10, 0L, List.of()))
                .isEmpty();
    }

    @Test
    void emptyConversationTwoSendersSameClientMsgIdAndDefaultBatchUnreadBaseline() {
        InMemoryMongoHarness harness = new InMemoryMongoHarness();
        MongoMessageHistoryRepository repository = harness.repository();

        String emptyConv = "g:mongo-empty";
        assertThat(repository.findCommittedMaxSeq(emptyConv)).isZero();
        assertThat(repository.findMinSeq(emptyConv)).isZero();
        assertThat(repository.findMaxPersistedSeq(emptyConv, null)).isZero();
        assertThat(repository.findRecentMessages(emptyConv, 10)).isEmpty();

        String groupConv = "g:mongo-shared-cli";
        HistoryCommitInput fromU1 = commitInput(0, groupConv, "u1", null, "mongo-shared-cli", "same-cli", "hi-1", 1L);
        HistoryCommitInput fromU2 = commitInput(1, groupConv, "u2", null, "mongo-shared-cli", "same-cli", "hi-2", 1L);
        List<HistoryCommitResult> committed = repository.commitBatch(List.of(fromU1, fromU2));

        assertThat(committed).extracting(HistoryCommitResult::seq).containsExactly(1L, 2L);
        assertThat(repository.findMappingByClientMessageId(groupConv, "u1", "same-cli").getSeq()).isEqualTo(1L);
        assertThat(repository.findMappingByClientMessageId(groupConv, "u2", "same-cli").getSeq()).isEqualTo(2L);

        // Mongo 未覆写 countUnreadMessagesBatch，默认组合行为按会话逐项委托（2 个非空区间 => 2 次 countUnreadMessages 调用）。
        MongoTemplate mockTemplate = mock(MongoTemplate.class);
        MongoMessageHistoryRepository mockRepo = new MongoMessageHistoryRepository(mockTemplate, new ObjectMapper());
        when(mockTemplate.find(any(Query.class), eq(MessageBlockDoc.class))).thenReturn(List.of());
        com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest r1 =
                new com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest();
        r1.setConversationId("s:u1:u2");
        r1.setBeginSeq(0L);
        r1.setEndSeq(10L);
        com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest r2 =
                new com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest();
        r2.setConversationId("s:u1:u3");
        r2.setBeginSeq(0L);
        r2.setEndSeq(10L);
        Map<String, Long> batchUnread = mockRepo.countUnreadMessagesBatch("u1", List.of(r1, r2));
        assertThat(batchUnread).containsEntry("s:u1:u2", 0L).containsEntry("s:u1:u3", 0L);
        verify(mockTemplate, times(2)).find(any(Query.class), eq(MessageBlockDoc.class));
    }

    @Test
    void findSlotAndCommitShouldDecodeBinaryAndDefensivelyCopySnapshotFields() {
        byte[] nonUtf8 = new byte[]{(byte) 0xFF, 0x00, (byte) 0xFE, 0x01, (byte) 0x80};
        org.bson.types.Binary binary = new org.bson.types.Binary(nonUtf8.clone());
        MessageSlot storedSlot = new MessageSlot();
        storedSlot.setSeq(1L);
        storedSlot.setServerMsgId("srv-bin");
        storedSlot.setClientMsgId("cli-bin");
        storedSlot.setSenderId("u1");
        storedSlot.setReceiverId("u2");
        storedSlot.setContent(binary);
        MessageBlockDoc block = blockDoc("s:u1:u2", 0L, List.of(storedSlot));

        MongoTemplate mockTemplate = mock(MongoTemplate.class);
        when(mockTemplate.findOne(any(Query.class), eq(MessageBlockDoc.class))).thenReturn(block);
        MongoMessageHistoryRepository mockRepo =
                new MongoMessageHistoryRepository(mockTemplate, new ObjectMapper());

        MessageSlot read = mockRepo.findSlot("s:u1:u2", 1L);
        assertThat(read).isNotNull();
        assertThat(read.getContent()).isInstanceOf(byte[].class).isEqualTo(nonUtf8);
        ((byte[]) read.getContent())[0] = 0x11;
        assertThat(binary.getData()).isEqualTo(nonUtf8);

        InMemoryMongoHarness store = new InMemoryMongoHarness();
        MongoMessageHistoryRepository repo = store.repository(0L);
        Message incoming = rawMessage("u1", "u2", null, "cli-copy", ContentType.TEXT, "seed");
        incoming.setContent(nonUtf8.clone());
        Map<String, String> attrs = new LinkedHashMap<>();
        attrs.put("k", "v");
        incoming.setAttributes(attrs);
        HistoryCommitResult committed = repo.commitBatch(List.of(
                commitInput(0, "s:u1:u2", incoming, 0L))).get(0);

        incoming.getContent()[0] = 0x22;
        incoming.getOptions().setNeedUnreadCount(false);
        incoming.getAttributes().put("k", "mutated");

        assertThat(committed.snapshot().contentBytes()).isEqualTo(nonUtf8);
        assertThat(committed.snapshot().getOptions().getNeedUnreadCount()).isTrue();
        assertThat(committed.snapshot().getAttributes()).containsExactly(Map.entry("k", "v"));
    }

    private static HistoryCommitInput commitInput(
            int originalIndex,
            String conversationId,
            String senderId,
            String receiverId,
            String groupId,
            String clientMsgId,
            String text,
            long candidateMembershipVersion) {
        Message msg = rawMessage(senderId, receiverId, groupId, clientMsgId, ContentType.TEXT, text);
        return commitInput(originalIndex, conversationId, msg, candidateMembershipVersion);
    }

    private static HistoryCommitInput replayOnlyInput(HistoryCommitInput input) {
        return new HistoryCommitInput(
                input.originalIndex(),
                input.conversationId(),
                input.payloadFingerprint(),
                input.message(),
                input.candidateMembershipVersion(),
                true);
    }

    private static HistoryCommitInput commitInput(
            int originalIndex,
            String conversationId,
            Message message,
            long candidateMembershipVersion) {
        return new HistoryCommitInput(
                originalIndex,
                conversationId,
                MessageSendFingerprint.payload(message),
                message,
                candidateMembershipVersion,
                false);
    }

    private static Message rawMessage(
            String senderId,
            String receiverId,
            String groupId,
            String clientMsgId,
            ContentType contentType,
            String text) {
        Message message = new Message();
        message.setSenderId(senderId);
        message.setReceiverId(receiverId);
        message.setGroupId(groupId);
        message.setClientMsgId(clientMsgId);
        message.setChatType(groupId != null ? ChatType.GROUP : ChatType.PRIVATE);
        message.setContentType(contentType);
        message.setContent(text.getBytes(StandardCharsets.UTF_8));
        message.setSendTime(1_000L);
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

    /**
     * 基于内存集合与事务快照的测试替身（仅用于单测验证仓储逻辑与回滚契约，不可替代真实 MongoDB 副本集验证）。
     */
    private static final class InMemoryMongoHarness {

        private Map<String, ConversationSequenceDoc> sequences = new LinkedHashMap<>();
        private Map<String, MessageBlockDoc> blocks = new LinkedHashMap<>();
        private Map<String, MessageIdMappingDoc> mappings = new LinkedHashMap<>();
        private Map<String, AttachmentMetadataDoc> attachments = new LinkedHashMap<>();
        private Map<String, MessageMutationDoc> mutations = new LinkedHashMap<>();
        private final List<String> lockedSequenceOrder = new ArrayList<>();
        private final AtomicInteger transactionAttempts = new AtomicInteger();
        private final AtomicInteger transientFailuresRemaining = new AtomicInteger();
        private final MongoTemplate mongoTemplate = mock(MongoTemplate.class);
        private final TransactionOperations transactionOperations;

        private InMemoryMongoHarness() {
            this.transactionOperations = new TransactionOperations() {
                @Override
                public <T> T execute(TransactionCallback<T> action) {
                    transactionAttempts.incrementAndGet();
                    Snapshot snapshot = snapshot();
                    try {
                        if (transientFailuresRemaining.getAndDecrement() > 0) {
                            MongoException writeConflict = new MongoException(112, "WriteConflict");
                            writeConflict.addLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL);
                            throw writeConflict;
                        }
                        return action.doInTransaction(mock(TransactionStatus.class));
                    } catch (RuntimeException ex) {
                        restore(snapshot);
                        throw ex;
                    }
                }
            };
            wireMongoTemplate();
        }

        private MongoMessageHistoryRepository repository() {
            return repository(0L);
        }

        private MongoMessageHistoryRepository repository(long historyRetentionMillis) {
            return new MongoMessageHistoryRepository(
                    mongoTemplate,
                    new ObjectMapper(),
                    transactionOperations,
                    new ConversationSeqAllocator(),
                    historyRetentionMillis);
        }

        private void seedSequence(String conversationId, long maxSeq, long minSeq) {
            ConversationSequenceDoc doc = new ConversationSequenceDoc();
            doc.setId(conversationId);
            doc.setConversationId(conversationId);
            doc.setMaxSeq(maxSeq);
            doc.setMinSeq(minSeq);
            sequences.put(conversationId, doc);
        }

        private void removeBlock(String conversationId, long blockNo) {
            blocks.remove(conversationId + ":" + blockNo);
        }

        private void removeSlot(String conversationId, long seq) {
            long blockNo = (seq - 1L) / 100L;
            MessageBlockDoc block = blocks.get(conversationId + ":" + blockNo);
            if (block != null) {
                block.getMessageMap().remove(String.valueOf((seq - 1L) % 100L));
            }
        }

        private void ageMappingCreatedAt(String mappingId, Instant createdAt) {
            MessageIdMappingDoc doc = mappings.get(mappingId);
            if (doc != null) {
                doc.setCreatedAt(createdAt);
            }
        }

        @SuppressWarnings("unchecked")
        private void wireMongoTemplate() {
            when(mongoTemplate.findAndModify(
                    any(Query.class),
                    any(Update.class),
                    any(FindAndModifyOptions.class),
                    eq(ConversationSequenceDoc.class)))
                    .thenAnswer(inv -> {
                        Query query = inv.getArgument(0);
                        Update update = inv.getArgument(1);
                        String id = stringField(query.getQueryObject(), "_id");
                        lockedSequenceOrder.add(id);
                        return applySequenceUpdate(id, update, true);
                    });

            when(mongoTemplate.findAndModify(
                    any(Query.class),
                    any(Update.class),
                    any(FindAndModifyOptions.class),
                    eq(MessageMutationDoc.class)))
                    .thenAnswer(inv -> {
                        Query query = inv.getArgument(0);
                        Update update = inv.getArgument(1);
                        String id = stringField(query.getQueryObject(), "_id");
                        MessageMutationDoc doc = mutations.computeIfAbsent(id, key -> {
                            MessageMutationDoc created = new MessageMutationDoc();
                            created.setId(key);
                            Document setOnInsert = update.getUpdateObject().get("$setOnInsert", Document.class);
                            if (setOnInsert != null) {
                                created.setServerMsgId(setOnInsert.getString("serverMsgId"));
                                created.setConversationId(setOnInsert.getString("conversationId"));
                                created.setMutationType(setOnInsert.getInteger("mutationType"));
                                created.setOperatorUserId(setOnInsert.getString("operatorUserId"));
                                created.setCreatedAt(setOnInsert.get("createdAt", Instant.class));
                            }
                            return created;
                        });
                        return copyMutation(doc);
                    });

            when(mongoTemplate.upsert(any(Query.class), any(Update.class), eq(ConversationSequenceDoc.class)))
                    .thenAnswer(inv -> {
                        Query query = inv.getArgument(0);
                        Update update = inv.getArgument(1);
                        String id = stringField(query.getQueryObject(), "_id");
                        applySequenceUpdate(id, update, false);
                        return null;
                    });

            when(mongoTemplate.findOne(any(Query.class), eq(ConversationSequenceDoc.class)))
                    .thenAnswer(inv -> {
                        Query query = inv.getArgument(0);
                        String id = stringField(query.getQueryObject(), "_id");
                        return copySequence(sequences.get(id));
                    });

            when(mongoTemplate.find(any(Query.class), eq(ConversationSequenceDoc.class)))
                    .thenAnswer(inv -> {
                        Query query = inv.getArgument(0);
                        List<String> ids = inField(query.getQueryObject(), "_id");
                        List<ConversationSequenceDoc> out = new ArrayList<>();
                        for (String id : ids) {
                            ConversationSequenceDoc doc = sequences.get(id);
                            if (doc != null) {
                                out.add(copySequence(doc));
                            }
                        }
                        return out;
                    });

            when(mongoTemplate.find(any(Query.class), eq(MessageIdMappingDoc.class)))
                    .thenAnswer(inv -> {
                        Query query = inv.getArgument(0);
                        Document q = query.getQueryObject();
                        List<String> ids = inField(q, "_id");
                        List<String> convs = inField(q, "conversationId");
                        List<MessageIdMappingDoc> out = new ArrayList<>();
                        for (String id : ids) {
                            MessageIdMappingDoc doc = mappings.get(id);
                            if (doc != null && (convs.isEmpty() || convs.contains(doc.getConversationId()))) {
                                out.add(copyMapping(doc));
                            }
                        }
                        return out;
                    });

            when(mongoTemplate.findOne(any(Query.class), eq(MessageIdMappingDoc.class)))
                    .thenAnswer(inv -> {
                        Query query = inv.getArgument(0);
                        Document q = query.getQueryObject();
                        String id = stringField(q, "_id");
                        if (id != null) {
                            return copyMapping(mappings.get(id));
                        }
                        String conv = stringField(q, "conversationId");
                        String sender = stringField(q, "senderId");
                        String client = stringField(q, "clientMsgId");
                        for (MessageIdMappingDoc doc : mappings.values()) {
                            if (conv != null && conv.equals(doc.getConversationId())
                                    && sender != null && sender.equals(doc.getSenderId())
                                    && client != null && client.equals(doc.getClientMsgId())) {
                                return copyMapping(doc);
                            }
                        }
                        return null;
                    });

            when(mongoTemplate.findOne(any(Query.class), eq(MessageBlockDoc.class)))
                    .thenAnswer(inv -> {
                        Query query = inv.getArgument(0);
                        Document q = query.getQueryObject();
                        String id = stringField(q, "_id");
                        return copyBlock(blocks.get(id));
                    });

            when(mongoTemplate.find(any(Query.class), eq(MessageBlockDoc.class)))
                    .thenAnswer(inv -> {
                        Query query = inv.getArgument(0);
                        Document q = query.getQueryObject();
                        List<String> ids = inField(q, "_id");
                        List<String> convs = inField(q, "conversationId");
                        if (!ids.isEmpty()) {
                            List<MessageBlockDoc> out = new ArrayList<>();
                            for (String id : ids) {
                                MessageBlockDoc doc = blocks.get(id);
                                if (doc != null && (convs.isEmpty() || convs.contains(doc.getConversationId()))) {
                                    out.add(copyBlock(doc));
                                }
                            }
                            return out;
                        }
                        String conv = stringField(q, "conversationId");
                        Document blockRange = q.get("blockNo", Document.class);
                        long gte = blockRange == null ? 0L : ((Number) blockRange.get("$gte")).longValue();
                        long lte = blockRange == null ? Long.MAX_VALUE : ((Number) blockRange.get("$lte")).longValue();
                        return blocks.values().stream()
                                .filter(b -> conv == null || conv.equals(b.getConversationId()))
                                .filter(b -> b.getBlockNo() != null && b.getBlockNo() >= gte && b.getBlockNo() <= lte)
                                .sorted(Comparator.comparing(MessageBlockDoc::getBlockNo))
                                .map(InMemoryMongoHarness::copyBlock)
                                .toList();
                    });

            when(mongoTemplate.findById(any(), eq(AttachmentMetadataDoc.class)))
                    .thenAnswer(inv -> copyAttachment(attachments.get(String.valueOf((Object) inv.getArgument(0)))));

            when(mongoTemplate.find(any(Query.class), eq(MessageMutationDoc.class)))
                    .thenAnswer(inv -> {
                        Query query = inv.getArgument(0);
                        List<String> ids = inField(query.getQueryObject(), "_id");
                        List<MessageMutationDoc> out = new ArrayList<>();
                        for (String id : ids) {
                            MessageMutationDoc doc = mutations.get(id);
                            if (doc != null) {
                                out.add(copyMutation(doc));
                            }
                        }
                        return out;
                    });

            when(mongoTemplate.bulkOps(any(BulkOperations.BulkMode.class), any(Class.class)))
                    .thenAnswer(inv -> {
                        Class<?> entityClass = inv.getArgument(1);
                        return createBulkOps(entityClass);
                    });
        }

        private BulkOperations createBulkOps(Class<?> entityClass) {
            BulkOperations bulk = mock(BulkOperations.class);
            List<Map.Entry<Query, Update>> ops = new ArrayList<>();
            when(bulk.upsert(any(Query.class), any(Update.class))).thenAnswer(inv -> {
                ops.add(Map.entry(inv.getArgument(0), inv.getArgument(1)));
                return bulk;
            });
            when(bulk.updateOne(any(Query.class), any(Update.class))).thenAnswer(inv -> {
                ops.add(Map.entry(inv.getArgument(0), inv.getArgument(1)));
                return bulk;
            });
            when(bulk.execute()).thenAnswer(inv -> {
                for (Map.Entry<Query, Update> entry : ops) {
                    applyBulkOp(entityClass, entry.getKey(), entry.getValue());
                }
                return BulkWriteResult.unacknowledged();
            });
            return bulk;
        }

        private void applyBulkOp(Class<?> entityClass, Query query, Update update) {
            String id = stringField(query.getQueryObject(), "_id");
            if (entityClass == ConversationSequenceDoc.class) {
                applySequenceUpdate(id, update, false);
            } else if (entityClass == MessageBlockDoc.class) {
                Document updateObj = update.getUpdateObject();
                Document setOnInsert = updateObj.get("$setOnInsert", Document.class);
                Document set = updateObj.get("$set", Document.class);
                MessageBlockDoc doc = blocks.computeIfAbsent(id, key -> {
                    MessageBlockDoc created = new MessageBlockDoc();
                    created.setId(key);
                    if (setOnInsert != null) {
                        created.setConversationId(setOnInsert.getString("conversationId"));
                        created.setBlockNo(setOnInsert.getLong("blockNo"));
                        created.setCreatedAt(setOnInsert.get("createdAt", Instant.class));
                        created.setStartSeq(setOnInsert.getLong("startSeq"));
                        created.setEndSeq(setOnInsert.getLong("endSeq"));
                    }
                    return created;
                });
                if (set != null) {
                    for (Map.Entry<String, Object> field : set.entrySet()) {
                        if (field.getKey().startsWith("messages.")) {
                            String slotIndex = field.getKey().substring("messages.".length());
                            doc.getMessageMap().put(slotIndex, (MessageSlot) field.getValue());
                        } else if ("updatedAt".equals(field.getKey())) {
                            doc.setUpdatedAt((Instant) field.getValue());
                        }
                    }
                }
            } else if (entityClass == AttachmentMetadataDoc.class) {
                Document setOnInsert = update.getUpdateObject().get("$setOnInsert", Document.class);
                attachments.computeIfAbsent(id, key -> {
                    AttachmentMetadataDoc created = new AttachmentMetadataDoc();
                    created.setId(key);
                    if (setOnInsert != null) {
                        created.setCreatedAt(setOnInsert.get("createdAt", Instant.class));
                        created.setConversationId(setOnInsert.getString("conversationId"));
                        created.setServerMsgId(setOnInsert.getString("serverMsgId"));
                        created.setClientMsgId(setOnInsert.getString("clientMsgId"));
                        created.setSeq(setOnInsert.getLong("seq"));
                        created.setSenderId(setOnInsert.getString("senderId"));
                        created.setContentType(setOnInsert.getInteger("contentType"));
                        created.setSendTime(setOnInsert.getLong("sendTime"));
                    }
                    return created;
                });
            } else if (entityClass == MessageIdMappingDoc.class) {
                Document setOnInsert = update.getUpdateObject().get("$setOnInsert", Document.class);
                mappings.computeIfAbsent(id, key -> {
                    MessageIdMappingDoc created = new MessageIdMappingDoc();
                    created.setId(key);
                    if (setOnInsert != null) {
                        created.setCreatedAt(setOnInsert.get("createdAt", Instant.class));
                        created.setConversationId(setOnInsert.getString("conversationId"));
                        created.setClientMsgId(setOnInsert.getString("clientMsgId"));
                        created.setServerMsgId(setOnInsert.getString("serverMsgId"));
                        created.setSeq(setOnInsert.getLong("seq"));
                        created.setSenderId(setOnInsert.getString("senderId"));
                        created.setSendTime(setOnInsert.getLong("sendTime"));
                        created.setPayloadFingerprint(setOnInsert.getString("payloadFingerprint"));
                    }
                    return created;
                });
            }
        }

        private ConversationSequenceDoc applySequenceUpdate(String id, Update update, boolean returnNew) {
            Document updateObj = update.getUpdateObject();
            Document setOnInsert = updateObj.get("$setOnInsert", Document.class);
            Document set = updateObj.get("$set", Document.class);
            Document inc = updateObj.get("$inc", Document.class);
            ConversationSequenceDoc doc = sequences.computeIfAbsent(id, key -> {
                ConversationSequenceDoc created = new ConversationSequenceDoc();
                created.setId(key);
                if (setOnInsert != null) {
                    created.setConversationId(setOnInsert.getString("conversationId"));
                    if (setOnInsert.get("maxSeq") instanceof Number n) {
                        created.setMaxSeq(n.longValue());
                    }
                    if (setOnInsert.get("minSeq") instanceof Number n) {
                        created.setMinSeq(n.longValue());
                    }
                    if (setOnInsert.get("lockVersion") instanceof Number n) {
                        created.setLockVersion(n.longValue());
                    }
                }
                return created;
            });
            if (set != null) {
                if (set.get("maxSeq") instanceof Number n) {
                    doc.setMaxSeq(n.longValue());
                }
                if (set.get("minSeq") instanceof Number n) {
                    doc.setMinSeq(n.longValue());
                }
            }
            if (inc != null && inc.get("lockVersion") instanceof Number n) {
                doc.setLockVersion(doc.getLockVersion() + n.longValue());
            }
            return returnNew ? copySequence(doc) : null;
        }

        private Snapshot snapshot() {
            Map<String, ConversationSequenceDoc> seqCopy = new LinkedHashMap<>();
            sequences.forEach((k, v) -> seqCopy.put(k, copySequence(v)));
            Map<String, MessageBlockDoc> blockCopy = new LinkedHashMap<>();
            blocks.forEach((k, v) -> blockCopy.put(k, copyBlock(v)));
            Map<String, MessageIdMappingDoc> mappingCopy = new LinkedHashMap<>();
            mappings.forEach((k, v) -> mappingCopy.put(k, copyMapping(v)));
            Map<String, AttachmentMetadataDoc> attCopy = new LinkedHashMap<>();
            attachments.forEach((k, v) -> attCopy.put(k, copyAttachment(v)));
            Map<String, MessageMutationDoc> mutCopy = new LinkedHashMap<>();
            mutations.forEach((k, v) -> mutCopy.put(k, copyMutation(v)));
            return new Snapshot(seqCopy, blockCopy, mappingCopy, attCopy, mutCopy);
        }

        private void restore(Snapshot snapshot) {
            this.sequences = snapshot.sequences();
            this.blocks = snapshot.blocks();
            this.mappings = snapshot.mappings();
            this.attachments = snapshot.attachments();
            this.mutations = snapshot.mutations();
        }

        private static String stringField(Document doc, String key) {
            Object val = doc.get(key);
            return val instanceof String s ? s : null;
        }

        private static List<String> inField(Document doc, String key) {
            Object val = doc.get(key);
            if (val instanceof String s) {
                return List.of(s);
            }
            if (val instanceof Document nested && nested.get("$in") instanceof Collection<?> col) {
                List<String> out = new ArrayList<>(col.size());
                for (Object item : col) {
                    if (item != null) {
                        out.add(String.valueOf(item));
                    }
                }
                return out;
            }
            return List.of();
        }

        private static ConversationSequenceDoc copySequence(ConversationSequenceDoc src) {
            if (src == null) {
                return null;
            }
            ConversationSequenceDoc copy = new ConversationSequenceDoc();
            copy.setId(src.getId());
            copy.setConversationId(src.getConversationId());
            copy.setMaxSeq(src.getMaxSeq());
            copy.setMinSeq(src.getMinSeq());
            copy.setLockVersion(src.getLockVersion());
            return copy;
        }

        private static MessageBlockDoc copyBlock(MessageBlockDoc src) {
            if (src == null) {
                return null;
            }
            MessageBlockDoc copy = new MessageBlockDoc();
            copy.setId(src.getId());
            copy.setConversationId(src.getConversationId());
            copy.setBlockNo(src.getBlockNo());
            copy.setStartSeq(src.getStartSeq());
            copy.setEndSeq(src.getEndSeq());
            copy.setCreatedAt(src.getCreatedAt());
            copy.setUpdatedAt(src.getUpdatedAt());
            copy.setMessageMap(src.getMessageMap());
            return copy;
        }

        private static MessageIdMappingDoc copyMapping(MessageIdMappingDoc src) {
            if (src == null) {
                return null;
            }
            MessageIdMappingDoc copy = new MessageIdMappingDoc();
            copy.setId(src.getId());
            copy.setConversationId(src.getConversationId());
            copy.setClientMsgId(src.getClientMsgId());
            copy.setServerMsgId(src.getServerMsgId());
            copy.setSeq(src.getSeq());
            copy.setSenderId(src.getSenderId());
            copy.setSendTime(src.getSendTime());
            copy.setPayloadFingerprint(src.getPayloadFingerprint());
            copy.setCreatedAt(src.getCreatedAt());
            return copy;
        }

        private static AttachmentMetadataDoc copyAttachment(AttachmentMetadataDoc src) {
            if (src == null) {
                return null;
            }
            AttachmentMetadataDoc copy = new AttachmentMetadataDoc();
            copy.setId(src.getId());
            copy.setConversationId(src.getConversationId());
            copy.setServerMsgId(src.getServerMsgId());
            copy.setClientMsgId(src.getClientMsgId());
            copy.setSeq(src.getSeq());
            copy.setSenderId(src.getSenderId());
            copy.setContentType(src.getContentType());
            copy.setSendTime(src.getSendTime());
            copy.setCreatedAt(src.getCreatedAt());
            return copy;
        }

        private static MessageMutationDoc copyMutation(MessageMutationDoc src) {
            if (src == null) {
                return null;
            }
            MessageMutationDoc copy = new MessageMutationDoc();
            copy.setId(src.getId());
            copy.setServerMsgId(src.getServerMsgId());
            copy.setConversationId(src.getConversationId());
            copy.setMutationType(src.getMutationType());
            copy.setOperatorUserId(src.getOperatorUserId());
            copy.setOperatorName(src.getOperatorName());
            copy.setTargetSenderId(src.getTargetSenderId());
            copy.setTargetSenderName(src.getTargetSenderName());
            copy.setReason(src.getReason());
            copy.setMutationVersion(src.getMutationVersion());
            copy.setCreatedAt(src.getCreatedAt());
            return copy;
        }

        private record Snapshot(
                Map<String, ConversationSequenceDoc> sequences,
                Map<String, MessageBlockDoc> blocks,
                Map<String, MessageIdMappingDoc> mappings,
                Map<String, AttachmentMetadataDoc> attachments,
                Map<String, MessageMutationDoc> mutations) {
        }
    }
}

