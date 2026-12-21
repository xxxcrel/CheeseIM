package com.cheeseocean.im.storage.jdbc.history;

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
import com.cheeseocean.im.common.api.event.HistoryEvent;
import com.cheeseocean.im.common.core.history.HistoryIdentityConflictException;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.AttachmentMetadata;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageMutation;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 关系型历史存储共享契约测试基类（TCK），供 PostgreSQL / MySQL 方言模块复用以保证语义严格等价。
 *
 * @author xxxcrel
 */
public abstract class AbstractMessageHistoryRepositoryContractTest {

    protected abstract MessageHistoryRepository repository();

    @Test
    void persistBatchShouldStoreMessagesAttachmentsAndMappingsAcrossConversations() {
        Message textMsg = message("u1", "u2", null, "c-1", "srv-1", 1L, ChatType.PRIVATE, ContentType.TEXT,
                "hello".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED);
        textMsg.setAttributes(Map.of("trace", "t-1"));
        Message imageMsg = message("u2", "u1", null, "c-2", "srv-2", 2L, ChatType.PRIVATE, ContentType.IMAGE,
                "{\"attachmentId\":\"att-1\",\"url\":\"https://cdn/1.png\"}".getBytes(StandardCharsets.UTF_8),
                true, MessageStatus.ACCEPTED);
        Message groupMsg = message("u3", null, "crew", "c-1", "srv-3", 1L, ChatType.GROUP, ContentType.TEXT,
                "group hi".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED);

        repository().persistBatch(List.of(
                historyEvent("s:u1:u2", List.of(imageMsg, textMsg)),
                historyEvent("g:crew", List.of(groupMsg))));

        MessageSlot slot1 = repository().findSlot("s:u1:u2", 1L);
        assertThat(slot1).isNotNull();
        assertThat(slot1.getServerMsgId()).isEqualTo("srv-1");
        assertThat(slot1.getContent()).isEqualTo("hello".getBytes(StandardCharsets.UTF_8));
        assertThat(slot1.getAttributes()).containsEntry("trace", "t-1");
        assertThat(slot1.getOptions().getNeedUnreadCount()).isTrue();

        AttachmentMetadata attachment = repository().findAttachmentMetadata("att-1");
        assertThat(attachment).isNotNull();
        assertThat(attachment.getConversationId()).isEqualTo("s:u1:u2");
        assertThat(attachment.getServerMsgId()).isEqualTo("srv-2");
        assertThat(attachment.getSeq()).isEqualTo(2L);

        MessageIdMapping byServer = repository().findMappingByServerMessageId("srv-2");
        assertThat(byServer).isNotNull();
        assertThat(byServer.getClientMsgId()).isEqualTo("c-2");
        assertThat(byServer.getSeq()).isEqualTo(2L);

        MessageIdMapping byClient = repository().findMappingByClientMessageId("g:crew", "u3", "c-1");
        assertThat(byClient).isNotNull();
        assertThat(byClient.getServerMsgId()).isEqualTo("srv-3");

        Map<String, MessageIdMapping> batchMappings =
                repository().findMappingsByServerMessageIds(List.of("srv-1", "srv-3", "srv-missing"));
        assertThat(batchMappings).containsOnlyKeys("srv-1", "srv-3");

        Set<Long> existing = repository().findExistingSeqs("s:u1:u2", List.of(1L, 2L, 99L));
        assertThat(existing).containsExactlyInAnyOrder(1L, 2L);
    }

    @Test
    void persistBatchShouldConvergeIdempotentReplayAndRollbackOnMappingConflict() {
        Message original = message("u1", null, "crew", "c-1", "srv-1", 1L, ChatType.GROUP, ContentType.TEXT,
                "first".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED);
        repository().persist(historyEvent("g:crew", List.of(original)));

        // 同身份重放必须幂等收敛。
        repository().persist(historyEvent("g:crew", List.of(original)));

        // 同 (conversationId, senderId, clientMsgId) 携带不同 serverMsgId 必须抛冲突并回滚整批。
        Message conflict = message("u1", null, "crew", "c-1", "srv-other", 2L, ChatType.GROUP, ContentType.TEXT,
                "conflict".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED);
        Message sibling = message("u2", null, "crew", "c-2", "srv-sibling", 3L, ChatType.GROUP, ContentType.TEXT,
                "sibling".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED);

        assertThatThrownBy(() -> repository().persistBatch(List.of(historyEvent("g:crew", List.of(conflict, sibling)))))
                .isInstanceOf(HistoryIdentityConflictException.class);
        assertThat(repository().findSlot("g:crew", 2L)).isNull();
        assertThat(repository().findSlot("g:crew", 3L)).isNull();

        // 同 (conversationId, seq) 携带不同 serverMsgId 与不同 clientMsgId 也必须拒绝裂脑并回滚映射。
        Message seqConflict = message("u2", null, "crew", "c-seq-conflict", "srv-seq-conflict", 1L,
                ChatType.GROUP, ContentType.TEXT, "overwrite".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED);
        assertThatThrownBy(() -> repository().persist(historyEvent("g:crew", List.of(seqConflict))))
                .isInstanceOf(HistoryIdentityConflictException.class);
        assertThat(repository().findMappingByClientMessageId("g:crew", "u2", "c-seq-conflict")).isNull();
        assertThat(repository().findSlot("g:crew", 1L).getServerMsgId()).isEqualTo("srv-1");

        // 验证批量按业务三元组查询映射与批量槽位查询。
        var idKey = new MessageHistoryRepository.ClientMessageIdentity("g:crew", "u1", "c-1");
        assertThat(repository().findMappingsByClientIdentities(List.of(idKey)))
                .containsKey(idKey)
                .extractingByKey(idKey)
                .extracting(MessageIdMapping::getServerMsgId, MessageIdMapping::getSeq)
                .containsExactly("srv-1", 1L);
        var slotKey = new MessageHistoryRepository.ConversationSeqKey("g:crew", 1L);
        assertThat(repository().findSlotsBatch(List.of(slotKey)))
                .containsKey(slotKey)
                .extractingByKey(slotKey)
                .extracting(MessageSlot::getServerMsgId)
                .isEqualTo("srv-1");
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
        List<Message> sparse = List.of(
                message("u2", "u1", null, "c-1", "srv-1", 10L, ChatType.PRIVATE, ContentType.TEXT,
                        "m10".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED),
                message("u2", "u1", null, "c-2", "srv-2", 2201L, ChatType.PRIVATE, ContentType.TEXT,
                        "m2201".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED),
                message("u2", "u1", null, "c-3", "srv-3", 2205L, ChatType.PRIVATE, ContentType.TEXT,
                        "m2205".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED),
                message("u2", "u1", null, "c-4", "srv-4", 4501L, ChatType.PRIVATE, ContentType.TEXT,
                        "m4501".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED));
        repository().persist(historyEvent("s:u1:u2", sparse));

        List<MessageSlot> recent = repository().findRecentMessages("s:u1:u2", 2);
        assertThat(recent).extracting(MessageSlot::getSeq).containsExactly(4501L, 2205L);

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
        assertThat(collected).containsExactly(10L, 2201L, 2205L, 4501L);
    }

    @Test
    void countUnreadMessagesShouldExcludeSelfNoUnreadRevokedAndHoles() {
        List<Message> batch = List.of(
                message("u2", null, "crew", "c-1", "srv-1", 1L, ChatType.GROUP, ContentType.TEXT,
                        "m1".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED),
                message("u1", null, "crew", "c-2", "srv-2", 2L, ChatType.GROUP, ContentType.TEXT,
                        "m2".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED),
                message("u2", null, "crew", "c-3", "srv-3", 3L, ChatType.GROUP, ContentType.TEXT,
                        "m3".getBytes(StandardCharsets.UTF_8), false, MessageStatus.ACCEPTED),
                message("u2", null, "crew", "c-5", "srv-5", 5L, ChatType.GROUP, ContentType.TEXT,
                        "m5".getBytes(StandardCharsets.UTF_8), true, MessageStatus.REVOKED),
                message("u3", null, "crew", "c-6", "srv-6", 6L, ChatType.GROUP, ContentType.TEXT,
                        "m6".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED),
                message("u3", null, "crew", "c-7", "srv-7", 7L, ChatType.GROUP, ContentType.TEXT,
                        "m7".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED),
                message("u4", null, "crew", "c-9", "srv-9", 9L, ChatType.GROUP, ContentType.TEXT,
                        "m9".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED),
                message("u4", null, "crew", "c-11", "srv-11", 11L, ChatType.GROUP, ContentType.TEXT,
                        "m11".getBytes(StandardCharsets.UTF_8), true, MessageStatus.ACCEPTED));
        repository().persist(historyEvent("g:crew", batch));
        repository().upsertMutation(mutation("srv-6:REVOKED", "srv-6", "g:crew", "u3", Instant.ofEpochMilli(10_000L)));

        long unread = repository().countUnreadMessages("g:crew", "u1", 1L, 10L);
        assertThat(unread).isEqualTo(2L);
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
    void shouldPersistMembershipVersionAndFilterRecentRangeUnreadAndMaxPersistedSeqByMultiEpochs() {
        String convId = "g:p003-epoch";
        Message m100 = groupMsg("u1", "p003-epoch", "c100", "s100", 100L, 1L);
        Message m101 = groupMsg("u1", "p003-epoch", "c101", "s101", 101L, 2L);
        Message m102 = groupMsg("u1", "p003-epoch", "c102", "s102", 102L, 3L);
        Message m103 = groupMsg("u1", "p003-epoch", "c103", "s103", 103L, 4L);
        repository().persist(historyEvent(convId, List.of(m100, m101, m102, m103)));

        // 退群重入区间：[1, 2) U [4, MAX)，绝不可见 v2(101) 与 v3(102)。
        List<MemberVersionRange> rejoinRanges = List.of(
                new MemberVersionRange(1L, 2L),
                new MemberVersionRange(4L, Long.MAX_VALUE));
        List<MemberVersionRange> closedOnly = List.of(new MemberVersionRange(1L, 2L));

        assertThat(repository().findMessagesBySeqRange(convId, 100L, 103L, 10, rejoinRanges).messages())
                .extracting(MessageSlot::getSeq)
                .containsExactly(100L, 103L);
        assertThat(repository().findRecentMessages(convId, 10, 100L, rejoinRanges))
                .extracting(MessageSlot::getSeq)
                .containsExactly(103L);
        assertThat(repository().countUnreadMessages(convId, "u2", 99L, 103L, rejoinRanges))
                .isEqualTo(2L);
        assertThat(repository().findMaxPersistedSeq(convId, closedOnly)).isEqualTo(100L);
        assertThat(repository().findMaxPersistedSeq(convId, rejoinRanges)).isEqualTo(103L);
        assertThat(repository().findMaxPersistedSeq(convId, List.of())).isEqualTo(0L);

        SeqRangeRequest batchReq = new SeqRangeRequest();
        batchReq.setConversationId(convId);
        batchReq.setVisibleVersionRanges(rejoinRanges);
        assertThat(repository().findMaxPersistedSeqBatch(List.of(batchReq))).containsEntry(convId, 103L);
    }

    @Test
    void countUnreadMessagesBatchShouldAggregateMultipleRangesWithHolesSelfRevokeAndEpochs() {
        String c1 = "s:u1:u2";
        String c2 = "g:batch-unread";
        String c3 = "s:u1:u3";
        // c1: seq 2(u2 valid), seq 3(u1 self), seq 5(u2 needUnread=false), seq 6(u2 revoked via mutation), seq 8(u2 valid) -> 2
        Message c1m2 = message("u2", "u1", null, "c1-2", "s1-2", 2L, ChatType.PRIVATE, ContentType.TEXT, "a".getBytes(), true, MessageStatus.ACCEPTED);
        Message c1m3 = message("u1", "u2", null, "c1-3", "s1-3", 3L, ChatType.PRIVATE, ContentType.TEXT, "b".getBytes(), true, MessageStatus.ACCEPTED);
        Message c1m5 = message("u2", "u1", null, "c1-5", "s1-5", 5L, ChatType.PRIVATE, ContentType.TEXT, "c".getBytes(), false, MessageStatus.ACCEPTED);
        Message c1m6 = message("u2", "u1", null, "c1-6", "s1-6", 6L, ChatType.PRIVATE, ContentType.TEXT, "d".getBytes(), true, MessageStatus.ACCEPTED);
        Message c1m8 = message("u2", "u1", null, "c1-8", "s1-8", 8L, ChatType.PRIVATE, ContentType.TEXT, "e".getBytes(), true, MessageStatus.ACCEPTED);
        repository().persist(historyEvent(c1, List.of(c1m2, c1m3, c1m5, c1m6, c1m8)));
        repository().upsertMutation(mutation("s1-6:REVOKED", "s1-6", c1, "u2", Instant.ofEpochMilli(30_000L)));

        // c2: v1(seq 10), v2(seq 11 excluded by epoch), v4(seq 12 included) -> 2
        Message c2m10 = groupMsg("u2", "batch-unread", "c2-10", "s2-10", 10L, 1L);
        Message c2m11 = groupMsg("u2", "batch-unread", "c2-11", "s2-11", 11L, 2L);
        Message c2m12 = groupMsg("u2", "batch-unread", "c2-12", "s2-12", 12L, 4L);
        repository().persist(historyEvent(c2, List.of(c2m10, c2m11, c2m12)));

        // c3: only self-sent message -> 0
        Message c3m1 = message("u1", "u3", null, "c3-1", "s3-1", 1L, ChatType.PRIVATE, ContentType.TEXT, "self".getBytes(), true, MessageStatus.ACCEPTED);
        repository().persist(historyEvent(c3, List.of(c3m1)));

        SeqRangeRequest r1 = new SeqRangeRequest();
        r1.setConversationId(c1);
        r1.setBeginSeq(1L);
        r1.setEndSeq(10L);

        SeqRangeRequest r2 = new SeqRangeRequest();
        r2.setConversationId(c2);
        r2.setBeginSeq(9L);
        r2.setEndSeq(15L);
        r2.setVisibleVersionRanges(List.of(
                new MemberVersionRange(1L, 2L),
                new MemberVersionRange(4L, Long.MAX_VALUE)));

        SeqRangeRequest r3 = new SeqRangeRequest();
        r3.setConversationId(c3);
        r3.setBeginSeq(0L);
        r3.setEndSeq(5L);

        Map<String, Long> counts = repository().countUnreadMessagesBatch("u1", List.of(r1, r2, r3));
        assertThat(counts)
                .containsEntry(c1, 2L)
                .containsEntry(c2, 2L)
                .containsEntry(c3, 0L);
    }

    private static Message groupMsg(
            String senderId, String groupId, String clientId, String serverId, long seq, long membershipVersion) {
        Message msg = message(
                senderId, null, groupId, clientId, serverId, seq,
                ChatType.GROUP, ContentType.TEXT, ("body-" + seq).getBytes(),
                true, MessageStatus.ACCEPTED);
        msg.setMembershipVersion(membershipVersion);
        return msg;
    }

    protected static HistoryEvent historyEvent(String conversationId, List<Message> messages) {
        HistoryEvent event = new HistoryEvent();
        event.setConversationId(conversationId);
        event.setMessages(messages);
        return event;
    }

    protected static Message message(
            String senderId,
            String receiverId,
            String groupId,
            String clientMsgId,
            String serverMsgId,
            long seq,
            ChatType chatType,
            ContentType contentType,
            byte[] content,
            boolean needUnreadCount,
            MessageStatus status) {
        Message message = new Message();
        message.setSenderId(senderId);
        message.setSenderNickName(senderId + "-nick");
        message.setReceiverId(receiverId);
        message.setGroupId(groupId);
        message.setClientMsgId(clientMsgId);
        message.setServerMsgId(serverMsgId);
        message.setSeq(seq);
        message.setChatType(chatType);
        message.setContentType(contentType);
        message.setContent(content);
        message.setSendTime(1_000L + seq);
        message.setCreateTime(1_000L + seq);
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
