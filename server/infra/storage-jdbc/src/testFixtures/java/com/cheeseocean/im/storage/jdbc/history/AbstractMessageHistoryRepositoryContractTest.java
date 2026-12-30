package com.cheeseocean.im.storage.jdbc.history;

import com.cheeseocean.im.common.api.business.domain.ConversationSequence;
import com.cheeseocean.im.common.api.dto.conversation.MemberVersionRange;
import com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.MessageMutationTypeEnum;
import com.cheeseocean.im.common.api.enums.MessageSource;
import com.cheeseocean.im.common.api.enums.MessageStatus;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.core.business.repository.ConversationSequenceRepository;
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
import com.cheeseocean.im.storage.jdbc.business.JdbcConversationSequenceRepository;
import com.cheeseocean.im.storage.jdbc.business.JdbcStorageRetentionCleaner;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.cheeseocean.im.storage.jdbc.jooq.tables.ImAttachmentMetadata.IM_ATTACHMENT_METADATA;
import static com.cheeseocean.im.storage.jdbc.jooq.tables.ImMessageHistory.IM_MESSAGE_HISTORY;
import static com.cheeseocean.im.storage.jdbc.jooq.tables.ImMessageIdMapping.IM_MESSAGE_ID_MAPPING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 关系型历史存储共享契约测试基类（TCK），供 PostgreSQL / MySQL 方言模块复用以保证语义严格等价。
 *
 * @author xxxcrel
 */
public abstract class AbstractMessageHistoryRepositoryContractTest {

    protected abstract MessageHistoryRepository repository();

    protected abstract DSLContext dsl();

    protected abstract TransactionTemplate transactionTemplate();

    protected abstract JdbcMessageHistoryRepository createRepository(long historyRetentionMillis);

    @Test
    void commitBatchShouldAllocateSeqsAndStoreMessagesAttachmentsAndMappingsAcrossConversations() {
        Message textMsg = message("u1", "u2", null, "c-1", null, ChatType.PRIVATE, ContentType.TEXT,
                "hello".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED, 1_001L);
        textMsg.setAttributes(Map.of("trace", "t-1"));
        Message imageMsg = message("u2", "u1", null, "c-2", null, ChatType.PRIVATE, ContentType.IMAGE,
                "{\"attachmentId\":\"att-1\",\"url\":\"https://cdn/1.png\"}".getBytes(StandardCharsets.UTF_8),
                true, MessageStatus.ACCEPTED, 1_002L);
        Message groupMsg = message("u3", null, "crew", "c-1", null, ChatType.GROUP, ContentType.TEXT,
                "group hi".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED, 1_003L);

        List<HistoryCommitResult> results = repository().commitBatch(List.of(
                commitInput(0, "s:u1:u2", textMsg, 0L),
                commitInput(1, "s:u1:u2", imageMsg, 0L),
                commitInput(2, "g:crew", groupMsg, 3L)));

        assertThat(results).hasSize(3);
        assertThat(results).extracting(HistoryCommitResult::status)
                .containsOnly(HistoryCommitStatus.NEWLY_COMMITTED);
        assertThat(results).extracting(HistoryCommitResult::seq).containsExactly(1L, 2L, 1L);
        assertThat(results.get(2).membershipVersion()).isEqualTo(3L);

        assertThat(repository().findCommittedMaxSeq("s:u1:u2")).isEqualTo(2L);
        assertThat(repository().findCommittedMaxSeq("g:crew")).isEqualTo(1L);

        assertThat(repository().findCommittedMaxSeqBatch(List.of("s:u1:u2", "g:crew", "missing")))
                .containsExactlyInAnyOrderEntriesOf(Map.of("s:u1:u2", 2L, "g:crew", 1L));

        MessageSlot slot1 = repository().findSlot("s:u1:u2", 1L);
        assertThat(slot1).isNotNull();
        assertThat(slot1.getServerMsgId()).isEqualTo(results.get(0).serverMsgId());
        assertThat(slot1.getContent()).isEqualTo("hello".getBytes(StandardCharsets.UTF_8));
        assertThat(slot1.getAttributes()).containsEntry("trace", "t-1");
        assertThat(slot1.getOptions().getNeedUnreadCount()).isTrue();

        AttachmentMetadata attachment = repository().findAttachmentMetadata("att-1");
        assertThat(attachment).isNotNull();
        assertThat(attachment.getConversationId()).isEqualTo("s:u1:u2");
        assertThat(attachment.getServerMsgId()).isEqualTo(results.get(1).serverMsgId());
        assertThat(attachment.getSeq()).isEqualTo(2L);

        MessageIdMapping byServer = repository().findMappingByServerMessageId(results.get(1).serverMsgId());
        assertThat(byServer).isNotNull();
        assertThat(byServer.getClientMsgId()).isEqualTo("c-2");
        assertThat(byServer.getSeq()).isEqualTo(2L);
        assertThat(byServer.getPayloadFingerprint()).isEqualTo(results.get(1).payloadFingerprint());

        MessageIdMapping byClient = repository().findMappingByClientMessageId("g:crew", "u3", "c-1");
        assertThat(byClient).isNotNull();
        assertThat(byClient.getServerMsgId()).isEqualTo(results.get(2).serverMsgId());

        Map<String, MessageIdMapping> batchMappings = repository().findMappingsByServerMessageIds(
                List.of(results.get(0).serverMsgId(), results.get(2).serverMsgId(), "srv-missing"));
        assertThat(batchMappings).containsOnlyKeys(results.get(0).serverMsgId(), results.get(2).serverMsgId());

        Set<Long> existing = repository().findExistingSeqs("s:u1:u2", List.of(1L, 2L, 99L));
        assertThat(existing).containsExactlyInAnyOrder(1L, 2L);
    }

    @Test
    void commitBatchShouldRejectNewGroupMessageWithoutMembershipVersion() {
        Message message = message("u9", null, "version-zero", "c-no-version", null,
                ChatType.GROUP, ContentType.TEXT, "body".getBytes(StandardCharsets.UTF_8),
                true, MessageStatus.ACCEPTED, 1_111L);
        String conversationId = "g:version-zero";

        assertThatThrownBy(() -> repository().commitBatch(List.of(
                new HistoryCommitInput(7, conversationId, MessageSendFingerprint.payload(message), message, 0L, false))))
                .isInstanceOf(IllegalStateException.class);
        assertThat(repository().findCommittedMaxSeq(conversationId)).isZero();
        assertThat(repository().findSlot(conversationId, 1L)).isNull();
        assertThat(repository().findMappingByClientMessageId(conversationId, "u9", "c-no-version")).isNull();
    }

    @Test
    void commitBatchShouldConvergeIdempotentReplayAndRollbackOnConflict() {
        Message original = message("u1", null, "crew", "c-1", "srv-1", ChatType.GROUP, ContentType.TEXT,
                "first".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED, 1_001L);
        String originalFp = MessageSendFingerprint.payload(original);
        List<HistoryCommitResult> initial = repository().commitBatch(
                List.of(new HistoryCommitInput(0, "g:crew", originalFp, original, 7L, false)));
        assertThat(initial.get(0).seq()).isEqualTo(1L);
        assertThat(initial.get(0).membershipVersion()).isEqualTo(7L);

        // 同身份重放必须幂等收敛，且不因新候选群版本覆盖首次已提交版本。
        List<HistoryCommitResult> replayed = repository().commitBatch(
                List.of(new HistoryCommitInput(4, "g:crew", originalFp, original, 99L, true)));
        assertThat(replayed).hasSize(1);
        assertThat(replayed.get(0).originalIndex()).isEqualTo(4);
        assertThat(replayed.get(0).status()).isEqualTo(HistoryCommitStatus.REPLAYED_EXISTING);
        assertThat(replayed.get(0).seq()).isEqualTo(1L);
        assertThat(replayed.get(0).serverMsgId()).isEqualTo("srv-1");
        assertThat(replayed.get(0).membershipVersion()).isEqualTo(7L);
        assertThat(repository().findCommittedMaxSeq("g:crew")).isEqualTo(1L);

        // 同 (conversationId, senderId, clientMsgId) 携带不同指纹必须抛冲突（携带冲突项原下标）并回滚整批。
        Message sibling = message("u2", null, "crew", "c-2", "srv-sibling", ChatType.GROUP, ContentType.TEXT,
                "sibling".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED, 1_002L);
        Message conflict = message("u1", null, "crew", "c-1", "srv-1", ChatType.GROUP, ContentType.TEXT,
                "tampered".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED, 1_003L);
        assertThatThrownBy(() -> repository().commitBatch(List.of(
                commitInput(2, "g:crew", sibling, 7L),
                commitInput(5, "g:crew", conflict, 7L))))
                .isInstanceOf(HistoryIdentityConflictException.class)
                .satisfies(ex -> assertThat(((HistoryIdentityConflictException) ex).getOriginalIndex()).isEqualTo(5));
        assertThat(repository().findCommittedMaxSeq("g:crew")).isEqualTo(1L);
        assertThat(repository().findSlot("g:crew", 2L)).isNull();
        assertThat(repository().findMappingByClientMessageId("g:crew", "u2", "c-2")).isNull();

        // 批内出现同身份异指纹也必须携带第二个冲突项的原下标抛出 HistoryIdentityConflictException。
        Message batchA = message("u3", null, "crew", "c-dup", null, ChatType.GROUP, ContentType.TEXT,
                "body-a".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED, 1_004L);
        Message batchB = message("u3", null, "crew", "c-dup", null, ChatType.GROUP, ContentType.TEXT,
                "body-b".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED, 1_005L);
        assertThatThrownBy(() -> repository().commitBatch(List.of(
                commitInput(3, "g:crew", batchA, 7L),
                commitInput(8, "g:crew", batchB, 7L))))
                .isInstanceOf(HistoryIdentityConflictException.class)
                .satisfies(ex -> assertThat(((HistoryIdentityConflictException) ex).getOriginalIndex()).isEqualTo(8));
        assertThat(repository().findCommittedMaxSeq("g:crew")).isEqualTo(1L);

        // 验证批量按业务三元组查询映射与批量槽位查询。
        var idKey = new MessageHistoryRepository.ClientMessageIdentity("g:crew", "u1", "c-1");
        assertThat(repository().findMappingsByClientIdentities(List.of(idKey)))
                .containsKey(idKey)
                .extractingByKey(idKey)
                .extracting(MessageIdMapping::getServerMsgId, MessageIdMapping::getSeq, MessageIdMapping::getPayloadFingerprint)
                .containsExactly("srv-1", 1L, originalFp);
        var slotKey = new MessageHistoryRepository.ConversationSeqKey("g:crew", 1L);
        assertThat(repository().findSlotsBatch(List.of(slotKey)))
                .containsKey(slotKey)
                .extractingByKey(slotKey)
                .extracting(MessageSlot::getServerMsgId)
                .isEqualTo("srv-1");

        // 删除映射后，仅重放不能重建历史或消耗新序号。
        dsl().deleteFrom(IM_MESSAGE_ID_MAPPING)
                .where(IM_MESSAGE_ID_MAPPING.CONVERSATION_ID.eq("g:crew"))
                .and(IM_MESSAGE_ID_MAPPING.SENDER_ID.eq("u1"))
                .and(IM_MESSAGE_ID_MAPPING.CLIENT_MSG_ID.eq("c-1"))
                .execute();
        assertThatThrownBy(() -> repository().commitBatch(List.of(
                new HistoryCommitInput(12, "g:crew", originalFp, original, 99L, true))))
                .isInstanceOf(HistoryIdentityConflictException.class)
                .satisfies(ex -> assertThat(((HistoryIdentityConflictException) ex).getOriginalIndex()).isEqualTo(12));
        assertThat(repository().findCommittedMaxSeq("g:crew")).isEqualTo(1L);
        assertThat(repository().findSlot("g:crew", 1L)).isNotNull();
        assertThat(repository().findMappingByClientMessageId("g:crew", "u1", "c-1")).isNull();
    }

    @Test
    void commitBatchShouldDeduplicateInBatchIdentitiesWithSingleSeqAllocation() {
        Message msgA = message("u1", "u2", null, "c-dup", null, ChatType.PRIVATE, ContentType.TEXT,
                "hello".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED, 1_001L);
        Message msgB = message("u2", "u1", null, "c-other", null, ChatType.PRIVATE, ContentType.TEXT,
                "world".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED, 1_002L);
        String fpA = MessageSendFingerprint.payload(msgA);
        String fpB = MessageSendFingerprint.payload(msgB);

        List<HistoryCommitResult> results = repository().commitBatch(List.of(
                new HistoryCommitInput(10, "s:u1:u2", fpA, msgA, 0L, false),
                new HistoryCommitInput(11, "s:u1:u2", fpB, msgB, 0L, false),
                new HistoryCommitInput(12, "s:u1:u2", fpA, msgA, 0L, false)));

        assertThat(results).hasSize(3);
        assertThat(results.get(0).originalIndex()).isEqualTo(10);
        assertThat(results.get(0).status()).isEqualTo(HistoryCommitStatus.NEWLY_COMMITTED);
        assertThat(results.get(0).seq()).isEqualTo(1L);

        assertThat(results.get(1).originalIndex()).isEqualTo(11);
        assertThat(results.get(1).status()).isEqualTo(HistoryCommitStatus.NEWLY_COMMITTED);
        assertThat(results.get(1).seq()).isEqualTo(2L);

        assertThat(results.get(2).originalIndex()).isEqualTo(12);
        assertThat(results.get(2).status()).isEqualTo(HistoryCommitStatus.REPLAYED_EXISTING);
        assertThat(results.get(2).seq()).isEqualTo(1L);
        assertThat(results.get(2).serverMsgId()).isEqualTo(results.get(0).serverMsgId());
        assertThat(results.get(2).sendTime()).isEqualTo(results.get(0).sendTime());
        assertThat(results.get(2).membershipVersion()).isEqualTo(results.get(0).membershipVersion());
        assertThat(results.get(2).snapshot()).isEqualTo(results.get(0).snapshot());

        assertThat(repository().findCommittedMaxSeq("s:u1:u2")).isEqualTo(2L);
    }

    @Test
    void commitBatchShouldSerializeConcurrentFirstWritesOnEmptyConversation() throws Exception {
        int threads = 8;
        int perThread = 5;
        String convId = "g:concurrent-first";
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<List<Long>>> tasks = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int worker = t;
                tasks.add(() -> {
                    startGate.await();
                    List<HistoryCommitInput> inputs = new ArrayList<>(perThread);
                    for (int i = 0; i < perThread; i++) {
                        Message msg = message(
                                "u" + worker,
                                null,
                                "concurrent-first",
                                "c-" + worker + "-" + i,
                                null,
                                ChatType.GROUP,
                                ContentType.TEXT,
                                ("m-" + worker + "-" + i).getBytes(StandardCharsets.UTF_8),
                                true,
                                MessageStatus.ACCEPTED,
                                2_000L + i);
                        inputs.add(commitInput(i, convId, msg, 1L));
                    }
                    return repository().commitBatch(inputs).stream()
                            .map(HistoryCommitResult::seq)
                            .toList();
                });
            }
            List<Future<List<Long>>> futures = new ArrayList<>(threads);
            for (Callable<List<Long>> task : tasks) {
                futures.add(pool.submit(task));
            }
            startGate.countDown();
            Set<Long> allSeqs = new HashSet<>();
            for (Future<List<Long>> future : futures) {
                allSeqs.addAll(future.get());
            }
            assertThat(allSeqs).hasSize(threads * perThread);
            for (long s = 1L; s <= (long) threads * perThread; s++) {
                assertThat(allSeqs).contains(s);
            }
            assertThat(repository().findCommittedMaxSeq(convId)).isEqualTo((long) threads * perThread);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void commitBatchShouldHandleReverseOrderMultiConversationBatchesWithoutDeadlock() throws Exception {
        int threads = 8;
        int rounds = 5;
        String convA = "g:conv-alpha";
        String convB = "g:conv-beta";
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int worker = t;
                tasks.add(() -> {
                    startGate.await();
                    for (int r = 0; r < rounds; r++) {
                        boolean forward = (worker + r) % 2 == 0;
                        String firstConv = forward ? convA : convB;
                        String secondConv = forward ? convB : convA;
                        Message m1 = message(
                                "u" + worker, null, firstConv.substring(2),
                                "c-" + worker + "-" + r + "-1", null,
                                ChatType.GROUP, ContentType.TEXT,
                                "a".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED, 3_000L);
                        Message m2 = message(
                                "u" + worker, null, secondConv.substring(2),
                                "c-" + worker + "-" + r + "-2", null,
                                ChatType.GROUP, ContentType.TEXT,
                                "b".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED, 3_001L);
                        List<HistoryCommitResult> res = repository().commitBatch(List.of(
                                commitInput(0, firstConv, m1, 1L),
                                commitInput(1, secondConv, m2, 1L)));
                        assertThat(res).hasSize(2);
                        assertThat(res.get(0).conversationId()).isEqualTo(firstConv);
                        assertThat(res.get(1).conversationId()).isEqualTo(secondConv);
                    }
                    return null;
                });
            }
            List<Future<Void>> futures = new ArrayList<>(threads);
            for (Callable<Void> task : tasks) {
                futures.add(pool.submit(task));
            }
            startGate.countDown();
            for (Future<Void> future : futures) {
                future.get();
            }
            long expectedPerConv = (long) threads * rounds;
            assertThat(repository().findCommittedMaxSeqBatch(List.of(convA, convB)))
                    .containsEntry(convA, expectedPerConv)
                    .containsEntry(convB, expectedPerConv);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void commitBatchShouldRollbackSequenceHistoryAndMappingOnAttachmentFailure() {
        String convId = "s:att-fail:u2";
        Message okMsg = message("att-fail", "u2", null, "c-ok", null, ChatType.PRIVATE, ContentType.TEXT,
                "ok".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED, 1_000L);
        Message badAttachmentMsg = message("att-fail", "u2", null, "c-bad-att", null, ChatType.PRIVATE,
                ContentType.IMAGE,
                "{\"attachmentId\":\"att-boom\"}".getBytes(StandardCharsets.UTF_8),
                true, MessageStatus.ACCEPTED, 1_001L);

        dsl().execute("ALTER TABLE im_attachment_metadata ADD CONSTRAINT chk_att_fail CHECK (attachment_id <> 'att-boom')");
        try {
            assertThatThrownBy(() -> repository().commitBatch(List.of(
                    commitInput(0, convId, okMsg, 0L),
                    commitInput(1, convId, badAttachmentMsg, 0L))))
                    .isInstanceOf(DataAccessException.class);
        } finally {
            dsl().execute("ALTER TABLE im_attachment_metadata DROP CONSTRAINT chk_att_fail");
        }

        assertThat(repository().findCommittedMaxSeq(convId)).isZero();
        assertThat(dsl().fetchCount(IM_MESSAGE_HISTORY, IM_MESSAGE_HISTORY.CONVERSATION_ID.eq(convId))).isZero();
        assertThat(dsl().fetchCount(IM_ATTACHMENT_METADATA, IM_ATTACHMENT_METADATA.CONVERSATION_ID.eq(convId))).isZero();
        assertThat(dsl().fetchCount(IM_MESSAGE_ID_MAPPING, IM_MESSAGE_ID_MAPPING.CONVERSATION_ID.eq(convId))).isZero();
    }

    @Test
    void commitBatchShouldReturnReplayedRevokedAndHandleMissingSlotIntegrityVsProvableExpiry() {
        String convId = "g:replay-states";
        Message m1 = message("u1", null, "replay-states", "c-rev", "srv-rev", ChatType.GROUP, ContentType.TEXT,
                "recall-me".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED, 1_000L);
        String fp1 = MessageSendFingerprint.payload(m1);
        repository().commitBatch(List.of(new HistoryCommitInput(0, convId, fp1, m1, 2L, false)));
        repository().upsertMutation(mutation("srv-rev:REVOKED", "srv-rev", convId, "u1", Instant.ofEpochMilli(5_000L)));

        List<HistoryCommitResult> revokedReplay = repository().commitBatch(
                List.of(new HistoryCommitInput(3, convId, fp1, m1, 9L, true)));
        assertThat(revokedReplay).hasSize(1);
        assertThat(revokedReplay.get(0).status()).isEqualTo(HistoryCommitStatus.REPLAYED_REVOKED);
        assertThat(revokedReplay.get(0).seq()).isEqualTo(1L);
        assertThat(revokedReplay.get(0).membershipVersion()).isEqualTo(2L);
        assertThat(repository().findCommittedMaxSeq(convId)).isEqualTo(1L);

        // 删除历史正文但保留期未配置（默认 0）时，不得猜测过期或重新分号，必须抛出 HistoryIntegrityException。
        dsl().deleteFrom(IM_MESSAGE_HISTORY)
                .where(IM_MESSAGE_HISTORY.CONVERSATION_ID.eq(convId))
                .and(IM_MESSAGE_HISTORY.SEQ.eq(1L))
                .execute();

        assertThatThrownBy(() -> repository().commitBatch(
                List.of(new HistoryCommitInput(6, convId, fp1, m1, 2L, false))))
                .isInstanceOf(HistoryIntegrityException.class)
                .satisfies(ex -> {
                    HistoryIntegrityException integrity = (HistoryIntegrityException) ex;
                    assertThat(integrity.getOriginalIndex()).isEqualTo(6);
                    assertThat(integrity.getConversationId()).isEqualTo(convId);
                    assertThat(integrity.getClientMsgId()).isEqualTo("c-rev");
                });
        assertThat(repository().findCommittedMaxSeq(convId)).isEqualTo(1L);

        // 明确配置保留期且映射创建时间与发送时间均早于保留期时，判定为 REPLAYED_EXPIRED，且不重分配 seq。
        long expiredTimestamp = System.currentTimeMillis() - 120_000L;
        dsl().update(IM_MESSAGE_ID_MAPPING)
                .set(IM_MESSAGE_ID_MAPPING.CREATED_AT, expiredTimestamp)
                .set(IM_MESSAGE_ID_MAPPING.SEND_TIME, expiredTimestamp)
                .where(IM_MESSAGE_ID_MAPPING.CONVERSATION_ID.eq(convId))
                .and(IM_MESSAGE_ID_MAPPING.SENDER_ID.eq("u1"))
                .and(IM_MESSAGE_ID_MAPPING.CLIENT_MSG_ID.eq("c-rev"))
                .execute();
        JdbcMessageHistoryRepository retentionAwareRepo = createRepository(60_000L);
        List<HistoryCommitResult> expiredReplay = retentionAwareRepo.commitBatch(
                List.of(new HistoryCommitInput(9, convId, fp1, m1, 2L, true)));
        assertThat(expiredReplay).hasSize(1);
        assertThat(expiredReplay.get(0).originalIndex()).isEqualTo(9);
        assertThat(expiredReplay.get(0).status()).isEqualTo(HistoryCommitStatus.REPLAYED_EXPIRED);
        assertThat(expiredReplay.get(0).seq()).isEqualTo(1L);
        assertThat(expiredReplay.get(0).serverMsgId()).isEqualTo("srv-rev");
        assertThat(expiredReplay.get(0).snapshot()).isNull();
        assertThat(retentionAwareRepo.findCommittedMaxSeq(convId)).isEqualTo(1L);
    }

    @Test
    void deleteExpiredMappingsShouldProtectVisibleHistoryAndNeverRegressSequence() {
        String convId = "s:retention:u2";
        long nowMillis = System.currentTimeMillis();
        long oldCreatedAt = nowMillis - (100L * 86_400_000L);
        Message m1 = message("retention", "u2", null, "c-1", "srv-r1", ChatType.PRIVATE, ContentType.TEXT,
                "first".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED, oldCreatedAt);
        Message m2 = message("retention", "u2", null, "c-2", "srv-r2", ChatType.PRIVATE, ContentType.TEXT,
                "second".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED, oldCreatedAt);
        JdbcMessageHistoryRepository historyRepo = createRepository(0L);
        historyRepo.commitBatch(List.of(commitInput(0, convId, m1, 0L), commitInput(1, convId, m2, 0L)));

        dsl().update(IM_MESSAGE_ID_MAPPING)
                .set(IM_MESSAGE_ID_MAPPING.CREATED_AT, oldCreatedAt)
                .set(IM_MESSAGE_ID_MAPPING.SEND_TIME, oldCreatedAt)
                .where(IM_MESSAGE_ID_MAPPING.CONVERSATION_ID.eq(convId))
                .execute();

        // 历史正文仍存在时，所有清理入口均不得删除对应幂等映射。
        JdbcStorageRetentionCleaner cleaner = new JdbcStorageRetentionCleaner(null, historyRepo);
        assertThat(cleaner.cleanHistoryMappingsWithinBudget(nowMillis, 100, 5_000L)).isZero();
        assertThat(cleaner.cleanOnce(nowMillis, 30L * 86_400_000L, 100).deletedMappings()).isZero();
        assertThat(cleaner.cleanWithinBudget(nowMillis, 30L * 86_400_000L, 100, 5_000L).deletedMappings()).isZero();

        // 仅删除 seq=1 的历史正文，验证只清理 seq=1 映射而 seq=2 仍受保护，且 max_seq 不回退。
        dsl().deleteFrom(IM_MESSAGE_HISTORY)
                .where(IM_MESSAGE_HISTORY.CONVERSATION_ID.eq(convId))
                .and(IM_MESSAGE_HISTORY.SEQ.eq(1L))
                .execute();
        assertThat(cleaner.cleanHistoryMappingsWithinBudget(nowMillis, 100, 5_000L)).isEqualTo(1);
        assertThat(historyRepo.findMappingByClientMessageId(convId, "retention", "c-1")).isNull();
        assertThat(historyRepo.findMappingByClientMessageId(convId, "retention", "c-2")).isNotNull();

        dsl().deleteFrom(IM_MESSAGE_HISTORY)
                .where(IM_MESSAGE_HISTORY.CONVERSATION_ID.eq(convId))
                .and(IM_MESSAGE_HISTORY.SEQ.eq(2L))
                .execute();
        assertThat(cleaner.cleanOnce(nowMillis, 30L * 86_400_000L, 100).deletedMappings()).isEqualTo(1);
        assertThat(historyRepo.findCommittedMaxSeq(convId)).isEqualTo(2L);
    }

    @Test
    void sequenceReadAndMinSeqShouldMatchCommittedHistory() {
        String convId = "g:seq-read";
        Message m1 = message("u1", null, "seq-read", "c-1", null, ChatType.GROUP, ContentType.TEXT,
                "one".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED, 1_000L);
        Message m2 = message("u1", null, "seq-read", "c-2", null, ChatType.GROUP, ContentType.TEXT,
                "two".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED, 1_001L);
        repository().commitBatch(List.of(commitInput(0, convId, m1, 1L), commitInput(1, convId, m2, 1L)));

        repository().setMinSeq(convId, 1L);
        assertThat(repository().findMinSeq(convId)).isEqualTo(1L);
        assertThat(repository().findCommittedMaxSeq(convId)).isEqualTo(2L);

        ConversationSequenceRepository seqRepo =
                new JdbcConversationSequenceRepository(dsl(), transactionTemplate());
        ConversationSequence sequence = seqRepo.find(convId);
        assertThat(sequence).isNotNull();
        assertThat(sequence.getMaxSeq()).isEqualTo(2L);
        assertThat(sequence.getMinSeq()).isEqualTo(1L);
        assertThat(seqRepo.getMaxSeq(convId)).isEqualTo(2L);
        assertThat(seqRepo.getMinSeq(convId)).isEqualTo(1L);
        assertThat(seqRepo.getMaxSeqBatch(List.of(convId, "missing"))).containsExactlyInAnyOrderEntriesOf(
                Map.of(convId, 2L));
    }

    @Test
    void mappingIdShouldIsolateSendersAndColonValues() {
        String senderA = JdbcMessageHistoryRepository.mappingId("g:crew", "u1", "c-1");
        String senderB = JdbcMessageHistoryRepository.mappingId("g:crew", "u2", "c-1");
        String colonLeft = JdbcMessageHistoryRepository.mappingId("g:crew", "a:b", "c");
        String colonRight = JdbcMessageHistoryRepository.mappingId("g:crew", "a", "b:c");

        assertThat(senderA).isEqualTo("g:crew:u1:c-1");
        assertThat(senderB).isEqualTo("g:crew:u2:c-1");
        assertThat(senderA).isNotEqualTo(senderB);
        assertThat(colonLeft).isNotEqualTo(colonRight);
    }

    @Test
    void findRecentMessagesAndRangePaginationShouldRespectOrderingLimitsAndSparseHoles() {
        List<Message> msgs = List.of(
                message("u2", "u1", null, "c-1", "srv-1", ChatType.PRIVATE, ContentType.TEXT,
                        "m1".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED, 1_001L),
                message("u2", "u1", null, "c-2", "srv-2", ChatType.PRIVATE, ContentType.TEXT,
                        "m2".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED, 1_002L),
                message("u2", "u1", null, "c-3", "srv-3", ChatType.PRIVATE, ContentType.TEXT,
                        "m3".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED, 1_003L),
                message("u2", "u1", null, "c-4", "srv-4", ChatType.PRIVATE, ContentType.TEXT,
                        "m4".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED, 1_004L),
                message("u2", "u1", null, "c-5", "srv-5", ChatType.PRIVATE, ContentType.TEXT,
                        "m5".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED, 1_005L));
        List<HistoryCommitInput> inputs = new ArrayList<>(msgs.size());
        for (int i = 0; i < msgs.size(); i++) {
            inputs.add(commitInput(i, "s:u1:u2", msgs.get(i), 0L));
        }
        repository().commitBatch(inputs);
        // 删除 seq=2 模拟中间空洞，仅保留 1, 3, 4, 5。
        dsl().deleteFrom(IM_MESSAGE_HISTORY)
                .where(IM_MESSAGE_HISTORY.CONVERSATION_ID.eq("s:u1:u2"))
                .and(IM_MESSAGE_HISTORY.SEQ.eq(2L))
                .execute();

        List<MessageSlot> recent = repository().findRecentMessages("s:u1:u2", 2);
        assertThat(recent).extracting(MessageSlot::getSeq).containsExactly(5L, 4L);

        List<Long> collected = new ArrayList<>();
        long cursor = 1L;
        long endSeq = 1_000_000L;
        int pages = 0;
        while (cursor <= endSeq) {
            MessageHistoryRepository.MessageRangeSlice slice =
                    repository().findMessagesBySeqRange("s:u1:u2", cursor, endSeq, 2);
            pages++;
            slice.messages().stream().map(MessageSlot::getSeq).forEach(collected::add);
            if (slice.completed()) {
                assertThat(slice.coveredEndSeq()).isEqualTo(endSeq);
                break;
            }
            assertThat(slice.coveredEndSeq()).isGreaterThanOrEqualTo(cursor);
            cursor = slice.coveredEndSeq() + 1L;
        }
        assertThat(pages).isEqualTo(2);
        assertThat(collected).containsExactly(1L, 3L, 4L, 5L);
    }

    @Test
    void mutationsShouldUpsertIdempotentlyAndSyncByCompositeCursor() {
        Instant t1 = Instant.ofEpochMilli(20_000L);
        Instant t2 = Instant.ofEpochMilli(25_000L);
        MessageMutation first = mutation("srv-a:REVOKED", "srv-a", "g:crew", "u1", t1);
        MessageMutation duplicate = mutation("srv-a:REVOKED", "srv-a", "g:crew", "u2", t2);
        MessageMutation sameTsSecond = mutation("srv-b:REVOKED", "srv-b", "g:crew", "u1", t1);
        MessageMutation later = mutation("srv-c:REVOKED", "srv-c", "g:crew", "u1", t2);

        MessageMutation stored = repository().upsertMutation(first);
        MessageMutation converged = repository().upsertMutation(duplicate);
        repository().upsertMutation(sameTsSecond);
        repository().upsertMutation(later);

        assertThat(stored.getOperatorUserId()).isEqualTo("u1");
        assertThat(converged.getOperatorUserId()).isEqualTo("u1");
        assertThat(repository().findRevokedMutations(List.of("srv-a", "srv-c")))
                .extracting(MessageMutation::getServerMsgId)
                .containsExactlyInAnyOrder("srv-a", "srv-c");

        List<MessageMutation> page1 = repository().findMutationsAfter("g:crew", Instant.EPOCH, "", 1);
        assertThat(page1).extracting(MessageMutation::getId).containsExactly("srv-a:REVOKED");

        MessageMutation cursor = page1.get(0);
        List<MessageMutation> page2 = repository().findMutationsAfter("g:crew", cursor.getCreatedAt(), cursor.getId(), 10);
        assertThat(page2).extracting(MessageMutation::getId).containsExactly("srv-b:REVOKED", "srv-c:REVOKED");
    }

    @Test
    void findMutationsAfterAuthorizedShouldFilterByMinSeqAndVersionRangeAndAdvanceCursor() {
        String convId = "g:mut-auth";
        Message m1 = groupMsg("u1", "mut-auth", "c1", "s-v1", 10_001L);
        Message m2 = groupMsg("u1", "mut-auth", "c2", "s-v5", 10_002L);
        Message m3 = groupMsg("u1", "mut-auth", "c3", "s-v10", 10_003L);
        repository().commitBatch(List.of(
                commitInput(0, convId, m1, 1L),
                commitInput(1, convId, m2, 5L),
                commitInput(2, convId, m3, 10L)));

        repository().upsertMutation(mutation("s-v1:REVOKED", "s-v1", convId, "u1", Instant.ofEpochMilli(30_001L)));
        repository().upsertMutation(mutation("s-v5:REVOKED", "s-v5", convId, "u1", Instant.ofEpochMilli(30_002L)));
        repository().upsertMutation(mutation("s-v10:REVOKED", "s-v10", convId, "u1", Instant.ofEpochMilli(30_003L)));

        // V10 入群成员不得看到 V1-V9 的撤回记录，但游标必须越过前两条不可见记录。
        List<MemberVersionRange> ranges = List.of(new MemberVersionRange(10L, 11L));
        MessageHistoryRepository.MutationScanSlice page1 = repository().findMutationsAfterAuthorized(
                convId, Instant.EPOCH, "", 2, 0L, ranges);
        assertThat(page1.mutations()).isEmpty();
        assertThat(page1.hasMore()).isTrue();
        assertThat(page1.nextCreatedAt()).isEqualTo(Instant.ofEpochMilli(30_002L));
        assertThat(page1.nextMutationId()).isEqualTo("s-v5:REVOKED");

        MessageHistoryRepository.MutationScanSlice page2 = repository().findMutationsAfterAuthorized(
                convId, page1.nextCreatedAt(), page1.nextMutationId(), 2, 0L, ranges);
        assertThat(page2.mutations()).extracting(MessageMutation::getId).containsExactly("s-v10:REVOKED");
        assertThat(page2.hasMore()).isFalse();
    }

    @Test
    void shouldPersistMembershipVersionAndFilterRecentRangeUnreadAndMaxPersistedSeqByMultiEpochs() {
        String convId = "g:p003-epoch";
        Message m1 = groupMsg("u1", "p003-epoch", "c100", "s100", 1_001L);
        Message m2 = groupMsg("u1", "p003-epoch", "c101", "s101", 1_002L);
        Message m3 = groupMsg("u1", "p003-epoch", "c102", "s102", 1_003L);
        Message m4 = groupMsg("u1", "p003-epoch", "c103", "s103", 1_004L);
        repository().commitBatch(List.of(
                commitInput(0, convId, m1, 1L),
                commitInput(1, convId, m2, 2L),
                commitInput(2, convId, m3, 3L),
                commitInput(3, convId, m4, 4L)));

        // 退群重入区间：[1, 2) U [4, MAX)，绝不可见 v2(seq=2) 与 v3(seq=3)。
        List<MemberVersionRange> rejoinRanges = List.of(
                new MemberVersionRange(1L, 2L),
                new MemberVersionRange(4L, Long.MAX_VALUE));
        List<MemberVersionRange> closedOnly = List.of(new MemberVersionRange(1L, 2L));

        assertThat(repository().findMessagesBySeqRange(convId, 1L, 4L, 10, rejoinRanges).messages())
                .extracting(MessageSlot::getSeq)
                .containsExactly(1L, 4L);
        assertThat(repository().findRecentMessages(convId, 10, 1L, rejoinRanges))
                .extracting(MessageSlot::getSeq)
                .containsExactly(4L);
        assertThat(repository().findMaxPersistedSeq(convId, closedOnly)).isEqualTo(1L);
        assertThat(repository().findMaxPersistedSeq(convId, rejoinRanges)).isEqualTo(4L);
        assertThat(repository().findMaxPersistedSeq(convId, List.of())).isEqualTo(0L);

        SeqRangeRequest batchReq = new SeqRangeRequest();
        batchReq.setConversationId(convId);
        batchReq.setVisibleVersionRanges(rejoinRanges);
        assertThat(repository().findMaxPersistedSeqBatch(List.of(batchReq))).containsEntry(convId, 4L);
    }

    @Test
    void emptyConversationShouldReturnZeroBoundsAndTwoSendersMayShareClientMsgId() {
        String emptyConv = "g:empty-bounds";
        assertThat(repository().findCommittedMaxSeq(emptyConv)).isZero();
        assertThat(repository().findMinSeq(emptyConv)).isZero();
        assertThat(repository().findMaxPersistedSeq(emptyConv, null)).isZero();
        assertThat(repository().findRecentMessages(emptyConv, 10)).isEmpty();
        assertThat(repository().findRecentMessages(emptyConv, 10, 0L, List.of())).isEmpty();

        String groupConv = "g:shared-client-id";
        Message fromU1 = groupMsg("u1", "shared-client-id", "same-cli", "srv-u1", 1_001L);
        Message fromU2 = groupMsg("u2", "shared-client-id", "same-cli", "srv-u2", 1_002L);
        List<HistoryCommitResult> committed = repository().commitBatch(List.of(
                commitInput(0, groupConv, fromU1, 1L),
                commitInput(1, groupConv, fromU2, 1L)));

        assertThat(committed).hasSize(2);
        assertThat(committed).extracting(HistoryCommitResult::status)
                .containsOnly(HistoryCommitStatus.NEWLY_COMMITTED);
        assertThat(committed).extracting(HistoryCommitResult::seq).containsExactly(1L, 2L);
        assertThat(repository().findMappingByClientMessageId(groupConv, "u1", "same-cli").getServerMsgId())
                .isEqualTo("srv-u1");
        assertThat(repository().findMappingByClientMessageId(groupConv, "u2", "same-cli").getServerMsgId())
                .isEqualTo("srv-u2");
        assertThat(repository().findCommittedMaxSeq(groupConv)).isEqualTo(2L);

        // 清理全部历史行后，已提交上界不得回退。
        dsl().deleteFrom(IM_MESSAGE_HISTORY)
                .where(IM_MESSAGE_HISTORY.CONVERSATION_ID.eq(groupConv))
                .execute();
        assertThat(repository().findCommittedMaxSeq(groupConv)).isEqualTo(2L);
        assertThat(repository().findMaxPersistedSeq(groupConv, null)).isZero();
    }

    @Test
    void binaryPayloadAndSnapshotDefensiveCopyShouldRoundTripExactly() {
        byte[] nonUtf8 = new byte[]{(byte) 0xFF, 0x00, (byte) 0xFE, 0x01, (byte) 0x80, (byte) 0xC3, 0x28};
        Message incoming = message(
                "u1", "u2", null, "cli-bin", "srv-bin",
                ChatType.PRIVATE, ContentType.TEXT, nonUtf8.clone(),
                true, MessageStatus.ACCEPTED, 10_000L);
        Map<String, String> attrs = new LinkedHashMap<>();
        attrs.put("k", "v");
        incoming.setAttributes(attrs);

        HistoryCommitResult committed = repository().commitBatch(List.of(
                commitInput(0, "s:u1:u2", incoming, 0L))).get(0);

        incoming.getContent()[0] = 0x11;
        incoming.getOptions().setNeedUnreadCount(false);
        incoming.getAttributes().put("k", "mutated");

        assertThat(committed.snapshot().contentBytes()).isEqualTo(nonUtf8);
        assertThat(committed.snapshot().getOptions().getNeedUnreadCount()).isTrue();
        assertThat(committed.snapshot().getAttributes()).containsExactly(Map.entry("k", "v"));

        MessageSlot persisted = repository().findSlot("s:u1:u2", committed.seq());
        assertThat(persisted).isNotNull();
        assertThat(persisted.contentBytes()).isEqualTo(nonUtf8);
        assertThat(persisted.getReceiverId()).isEqualTo("u2");
        assertThat(persisted.getOptions().getNeedUnreadCount()).isTrue();
        assertThat(persisted.getAttributes()).containsExactly(Map.entry("k", "v"));
    }

    protected static HistoryCommitInput commitInput(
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

    private static Message groupMsg(
            String senderId, String groupId, String clientId, String serverId, long sendTime) {
        return message(
                senderId, null, groupId, clientId, serverId,
                ChatType.GROUP, ContentType.TEXT, ("body-" + clientId).getBytes(StandardCharsets.UTF_8),
                true, MessageStatus.ACCEPTED, sendTime);
    }

    protected static Message message(
            String senderId,
            String receiverId,
            String groupId,
            String clientMsgId,
            String serverMsgId,
            ChatType chatType,
            ContentType contentType,
            byte[] content,
            boolean needUnreadCount,
            MessageStatus status,
            long sendTime) {
        Message message = new Message();
        message.setSenderId(senderId);
        message.setSenderNickName(senderId + "-nick");
        message.setReceiverId(receiverId);
        message.setGroupId(groupId);
        message.setClientMsgId(clientMsgId);
        message.setServerMsgId(serverMsgId);
        message.setChatType(chatType);
        message.setContentType(contentType);
        message.setContent(content);
        message.setSendTime(sendTime);
        message.setCreateTime(sendTime);
        message.setStatus(status);
        message.setPlatformType(PlatformType.OSX);
        message.setSource(MessageSource.USER);
        MessageOptions options = new MessageOptions();
        options.setNeedUnreadCount(needUnreadCount);
        message.setOptions(options);
        return message;
    }

    protected static MessageMutation mutation(
            String id,
            String serverMsgId,
            String conversationId,
            String operatorUserId,
            Instant createdAt) {
        MessageMutation mutation = new MessageMutation();
        mutation.setId(id);
        mutation.setServerMsgId(serverMsgId);
        mutation.setConversationId(conversationId);
        mutation.setMutationType(MessageMutationTypeEnum.REVOKED.getCode());
        mutation.setOperatorUserId(operatorUserId);
        mutation.setOperatorName(operatorUserId);
        mutation.setTargetSenderId(operatorUserId);
        mutation.setTargetSenderName(operatorUserId);
        mutation.setReason("recalled");
        mutation.setMutationVersion(createdAt.toEpochMilli());
        mutation.setCreatedAt(createdAt);
        return mutation;
    }
}
