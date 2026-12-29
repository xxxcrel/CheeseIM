package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.protocol.QueueMessageMapper;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.history.HistoryCommitInput;
import com.cheeseocean.im.common.core.history.HistoryCommitResult;
import com.cheeseocean.im.common.core.history.HistoryCommitStatus;
import com.cheeseocean.im.common.core.history.HistoryIntegrityException;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.cheeseocean.im.common.core.queue.BatchMessageProcessingException;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.send.MessageSendFingerprint;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.postmaster.sender.MessageProducer;
import com.cheeseocean.im.postmaster.service.DefaultMessagePolicyEngine;
import com.cheeseocean.im.postmaster.service.GroupFanoutPlanner;
import com.cheeseocean.im.postmaster.service.GroupMembershipFacade;
import com.cheeseocean.im.postmaster.service.UserMaxSeqPersistenceWriter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P0-04 / C1 幂等与冲突隔离测试：覆盖历史库 {@code commitBatch} 唯一裁决下带新鲜时间戳重放、
 * 动态策略漂移、事务回滚后健康前缀重提交与冲突精准隔离、可重试存储异常以及管理重放恢复。
 *
 * @author xxxcrel
 */
class P004IngressAndHistoryIdempotencyTest {

    @Test
    void freshSendTimeReplayAfterRedisLossShouldRecoverPersistedSeqWithoutAllocatingSecondSeq() {
        QueueAdapter queue = mock(QueueAdapter.class);
        ConversationStateStore state = mock(ConversationStateStore.class);
        UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        InMemoryHistoryCommitRepo historyRepo = new InMemoryHistoryCommitRepo();

        String serverMsgId = "msg_stable_901";
        Message original = privateMessage(serverMsgId, "cli-901", "A", "B", "hello-901", 1_000_000L, true);
        historyRepo.seedPersisted("s:A:B", 42L, original);

        IngressEventListener listener = new IngressEventListener(
                new IngressPostCommitFanoutCoordinator(
                        new MessageProducer(queue, new ObjectMapper(), 786432),
                        new GroupFanoutPlanner(200, 10, 524288)),
                mock(GroupMembershipFacade.class),
                new DefaultMessagePolicyEngine(),
                state,
                writer,
                historyRepo,
                false);
        ReflectionTestUtils.setField(listener, "conversationService", mock(ConversationService.class));

        // 模拟网关重新受理并打上当前新鲜 sendTime，由历史库 commitBatch 唯一恢复既有映射
        Message replayWithFreshSendTime = privateMessage(serverMsgId, "cli-901", "A", "B", "hello-901",
                System.currentTimeMillis(), true);
        listener.onMessage(List.of(replayWithFreshSendTime));

        assertEquals(42L, replayWithFreshSendTime.getSeq(),
                "即使 sendTime 为当前新鲜时间，也必须恢复已落盘 seq=42 而非新分配 seq");
        assertEquals(1_000_000L, replayWithFreshSendTime.getSendTime(),
                "重放必须复原首次已提交 sendTime");
        assertEquals(42L, historyRepo.findCommittedMaxSeq("s:A:B"));
    }

    @Test
    void sameContentRetryWithNewerSendTimeAndChangedOfflinePushShouldNotTriggerFalseConflict() {
        QueueAdapter queue = mock(QueueAdapter.class);
        ConversationStateStore state = mock(ConversationStateStore.class);
        UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        InMemoryHistoryCommitRepo historyRepo = new InMemoryHistoryCommitRepo();

        IngressEventListener listener = new IngressEventListener(
                new IngressPostCommitFanoutCoordinator(
                        new MessageProducer(queue, new ObjectMapper(), 786432),
                        new GroupFanoutPlanner(200, 10, 524288)),
                mock(GroupMembershipFacade.class),
                new DefaultMessagePolicyEngine(),
                state,
                writer,
                historyRepo,
                false);
        ReflectionTestUtils.setField(listener, "conversationService", mock(ConversationService.class));

        long t0 = System.currentTimeMillis() - 10_000L;
        Message first = privateMessage("msg_same_1", "cli-same-1", "A", "B", "hello", t0, true);
        listener.onMessage(List.of(first));
        assertEquals(1L, first.getSeq());

        // 模拟网关重试生成更新的 sendTime，且接收方开启免打扰改变了 needOfflinePush：
        // 历史库 commitBatch 命中 REPLAYED_EXISTING 复原原 seq=1、sendTime=t0 与原快照，不触发冲突也不分配新 seq
        Message retry = privateMessage("msg_same_1", "cli-same-1", "A", "B", "hello", t0 + 9_000L, false);
        retry.setGatewayRecvAtMs(t0 + 9_000L);
        listener.onMessage(List.of(retry));

        assertEquals(2, historyRepo.commitCallCount);
        assertEquals(1L, retry.getSeq());
        assertEquals(t0, retry.getSendTime());
        assertEquals(1L, historyRepo.findCommittedMaxSeq("s:A:B"));
    }

    @Test
    void conflictingContentAfterRedisExpiryShouldRollbackBatchFinishHealthyPrefixAndIsolateConflict() {
        QueueAdapter queue = mock(QueueAdapter.class);
        List<Message> delivered = new ArrayList<>();
        doAnswer(inv -> {
            List<KeyedMessage<byte[]>> batch = inv.getArgument(1);
            for (KeyedMessage<byte[]> item : batch) {
                delivered.add(QueueMessageMapper.parse(item.payload()));
            }
            return null;
        }).when(queue).sendBatch(eq(TopicNames.DELIVERY), anyList());

        ConversationStateStore state = mock(ConversationStateStore.class);
        UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        InMemoryHistoryCommitRepo historyRepo = new InMemoryHistoryCommitRepo();

        String conflictId = "msg_conflict_after_ttl";
        historyRepo.seedPersisted("s:A:B", 42L,
                privateMessage(conflictId, "cli-c1", "A", "B", "original-body", 1_000_000L, true));

        IngressEventListener listener = new IngressEventListener(
                new IngressPostCommitFanoutCoordinator(
                        new MessageProducer(queue, new ObjectMapper(), 786432),
                        new GroupFanoutPlanner(200, 10, 524288)),
                mock(GroupMembershipFacade.class),
                new DefaultMessagePolicyEngine(),
                state,
                writer,
                historyRepo,
                true);
        ReflectionTestUtils.setField(listener, "conversationService", mock(ConversationService.class));

        long now = System.currentTimeMillis();
        Message prefixHealthy = privateMessage("msg_prefix_ok", "cli-ok-0", "C", "D", "healthy", now, true);
        Message tamperedReplay = privateMessage(conflictId, "cli-c1", "A", "B", "tampered-body", now, true);
        Message trailingHealthy = privateMessage("msg_trailing_ok", "cli-ok-2", "E", "F", "trailing", now, true);

        BatchMessageProcessingException ex = assertThrows(
                BatchMessageProcessingException.class,
                () -> listener.onMessage(List.of(prefixHealthy, tamperedReplay, trailingHealthy)));

        assertEquals(1, ex.getFailedIndex(), "必须精准定位冲突记录下标 1");
        assertTrue(ex.isNonRetryable());
        // 整批回滚后仅健康前缀被重新提交并投递，后缀不得提前提交，重放尾项正常推进。
        assertEquals(List.of("msg_prefix_ok"), delivered.stream().map(Message::getServerMsgId).toList());
        assertEquals(1L, historyRepo.findCommittedMaxSeq("s:C:D"));
        assertEquals(0L, historyRepo.findCommittedMaxSeq("s:E:F"));

        listener.onMessage(List.of(trailingHealthy));
        assertEquals(1L, historyRepo.findCommittedMaxSeq("s:E:F"));
        assertEquals(List.of("msg_prefix_ok", "msg_trailing_ok"),
                delivered.stream().map(Message::getServerMsgId).toList());
    }

    @Test
    void transientHistoryDbErrorShouldStayRetryableAndNeverBeClassifiedAsBadMessage() {
        QueueAdapter queue = mock(QueueAdapter.class);
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        when(historyRepo.commitBatch(anyList()))
                .thenThrow(new HistoryIntegrityException(0, "s:OK:0", "cli-ok-0", "corrupt slot/mapping"))
                .thenThrow(new IllegalStateException("database connection pool exhausted"));

        IngressEventListener listener = new IngressEventListener(
                new IngressPostCommitFanoutCoordinator(
                        new MessageProducer(queue, new ObjectMapper(), 786432),
                        new GroupFanoutPlanner(200, 10, 524288)),
                mock(GroupMembershipFacade.class),
                new DefaultMessagePolicyEngine(),
                mock(ConversationStateStore.class),
                mock(UserMaxSeqPersistenceWriter.class),
                historyRepo,
                true);

        Message ok0 = privateMessage("srv-ok-0", "cli-ok-0", "u1", "u2", "body", 1000L, true);
        HistoryIntegrityException integrityEx = assertThrows(
                HistoryIntegrityException.class,
                () -> listener.onMessage(List.of(ok0)));
        assertNull(BatchMessageProcessingException.unwrap(integrityEx));

        IllegalStateException dbEx = assertThrows(
                IllegalStateException.class,
                () -> listener.onMessage(List.of(ok0)));
        assertNull(BatchMessageProcessingException.unwrap(dbEx));
        assertEquals("database connection pool exhausted", dbEx.getMessage());
        verify(queue, never()).sendBatch(eq(TopicNames.DELIVERY), anyList());
    }

    @Test
    void adminRedriveWithDifferentServerMsgIdButSameBusinessIdentityShouldRecoverOriginalIdentityAndSeq() {
        QueueAdapter queue = mock(QueueAdapter.class);
        ConversationStateStore state = mock(ConversationStateStore.class);
        UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        InMemoryHistoryCommitRepo historyRepo = new InMemoryHistoryCommitRepo();

        historyRepo.seedPersisted("s:A:B", 77L,
                privateMessage("msg_original_stable", "cli-redrive-1", "A", "B", "redrive-body", 1_000_000L, true));

        IngressEventListener listener = new IngressEventListener(
                new IngressPostCommitFanoutCoordinator(
                        new MessageProducer(queue, new ObjectMapper(), 786432),
                        new GroupFanoutPlanner(200, 10, 524288)),
                mock(GroupMembershipFacade.class),
                new DefaultMessagePolicyEngine(),
                state,
                writer,
                historyRepo,
                false);
        ReflectionTestUtils.setField(listener, "conversationService", mock(ConversationService.class));

        // 模拟管理重放携带不同 serverMsgId 但相同业务三元组与相同正文
        Message redrive = privateMessage("msg_redrive_temp", "cli-redrive-1", "A", "B",
                "redrive-body", System.currentTimeMillis(), true);
        listener.onMessage(List.of(redrive));

        assertEquals("msg_original_stable", redrive.getServerMsgId(), "重放必须复原首次 serverMsgId");
        assertEquals(77L, redrive.getSeq(), "重放必须复用已绑定 seq=77");
        assertEquals(1_000_000L, redrive.getSendTime(), "重放必须复原首次 sendTime");
    }

    @Test
    void retryingSamePersistentMessage100TimesShouldProduceSingleHistoryRecordSingleSeqAndSingleMapping() {
        QueueAdapter queue = mock(QueueAdapter.class);
        ConversationStateStore state = mock(ConversationStateStore.class);
        UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        InMemoryHistoryCommitRepo historyRepo = new InMemoryHistoryCommitRepo();

        IngressEventListener listener = new IngressEventListener(
                new IngressPostCommitFanoutCoordinator(
                        new MessageProducer(queue, new ObjectMapper(), 786432),
                        new GroupFanoutPlanner(200, 10, 524288)),
                mock(GroupMembershipFacade.class),
                new DefaultMessagePolicyEngine(),
                state,
                writer,
                historyRepo,
                false);
        ReflectionTestUtils.setField(listener, "conversationService", mock(ConversationService.class));

        long baseSendTime = 1_735_000_000_000L;
        // 1. 连续单条重试 100 次（携带递增网关时间戳与动态 needOfflinePush 漂移）
        for (int attempt = 0; attempt < 100; attempt++) {
            Message retry = privateMessage(
                    "msg_retry_100",
                    "cli-retry-100",
                    "A",
                    "B",
                    "immutable-payload-100",
                    baseSendTime + attempt * 100L,
                    attempt % 2 == 0);
            retry.setGatewayRecvAtMs(baseSendTime + attempt * 100L);
            listener.onMessage(List.of(retry));

            assertEquals(1L, retry.getSeq(), "第 " + attempt + " 次重试必须复用唯一 seq=1，绝不分配第二个 seq");
            assertEquals(baseSendTime, retry.getSendTime(), "每次重放必须复原首次已提交 sendTime");
            assertEquals("msg_retry_100", retry.getServerMsgId());
        }

        // 2. 同批次内重复 100 条同一消息一并消费
        List<Message> inBatchDuplicates = new ArrayList<>(100);
        for (int i = 0; i < 100; i++) {
            inBatchDuplicates.add(privateMessage(
                    "msg_retry_100",
                    "cli-retry-100",
                    "A",
                    "B",
                    "immutable-payload-100",
                    baseSendTime + 50_000L + i,
                    false));
        }
        listener.onMessage(inBatchDuplicates);

        assertEquals(1, historyRepo.persistedSlots.size(), "仅允许产生 1 条持久化历史记录");
        assertEquals(1, historyRepo.byIdentity.size(), "仅允许产生 1 条幂等身份映射");
        assertEquals(1L, historyRepo.findCommittedMaxSeq("s:A:B"), "会话最大已提交 seq 必须严格停留在 1");
        assertNotNull(historyRepo.findMappingByClientMessageId("s:A:B", "A", "cli-retry-100"));
        assertEquals(1L, historyRepo.findMappingByClientMessageId("s:A:B", "A", "cli-retry-100").getSeq());
    }

    private static Message privateMessage(
            String serverMsgId, String clientMsgId, String senderId, String receiverId,
            String body, long sendTime, boolean needOfflinePush) {
        Message msg = new Message();
        msg.setServerMsgId(serverMsgId);
        msg.setClientMsgId(clientMsgId);
        msg.setSenderId(senderId);
        msg.setReceiverId(receiverId);
        msg.setChatType(ChatType.PRIVATE);
        msg.setContentType(ContentType.TEXT);
        msg.setContent(body.getBytes(StandardCharsets.UTF_8));
        msg.setSendTime(sendTime);
        msg.setCreateTime(sendTime);
        MessageOptions options = new MessageOptions();
        options.setNeedHistory(true);
        options.setNeedOnlinePush(true);
        options.setNeedOfflinePush(needOfflinePush);
        options.setNeedUnreadCount(true);
        msg.setOptions(options);
        return msg;
    }

    private static final class InMemoryHistoryCommitRepo extends AbstractInMemoryMessageHistoryRepository {
        int commitCallCount = 0;
        final List<MessageSlot> persistedSlots = new ArrayList<>();

        void seedPersisted(String convId, long seq, Message message) {
            String fp = MessageSendFingerprint.resolvePayloadFingerprint(message);
            MessageSlot slot = toSnapshotSlot(message, seq, 0L);
            persistedSlots.add(slot);
            ClientMessageIdentity id = new ClientMessageIdentity(convId, message.getSenderId(), message.getClientMsgId());
            byIdentity.put(id, new HistoryCommitResult(
                    0, convId, message.getSenderId(), message.getClientMsgId(),
                    message.getServerMsgId(), seq,
                    message.getSendTime() == null ? 0L : message.getSendTime(),
                    0L, fp, HistoryCommitStatus.REPLAYED_EXISTING, slot));
            maxSeqByConv.computeIfAbsent(convId, ignored -> new AtomicLong(0L))
                    .accumulateAndGet(seq, Math::max);
        }

        @Override
        public synchronized List<HistoryCommitResult> commitBatch(List<HistoryCommitInput> inputs) {
            commitCallCount++;
            // 第一阶段先做全批校验，模拟数据库事务整批回滚。
            validateNoFingerprintConflict(inputs);
            List<HistoryCommitResult> out = new ArrayList<>(inputs.size());
            for (HistoryCommitInput input : inputs) {
                HistoryCommitResult existing = byIdentity.get(input.identity());
                if (existing != null) {
                    out.add(replayCommitResult(input, existing, HistoryCommitStatus.REPLAYED_EXISTING));
                    continue;
                }
                long seq = nextSeq(input.conversationId());
                Message msg = input.message();
                long sendTime = msg.getSendTime() == null ? 0L : msg.getSendTime();
                MessageSlot slot = toSnapshotSlot(msg, seq, input.candidateMembershipVersion());
                persistedSlots.add(slot);
                HistoryCommitResult committed = new HistoryCommitResult(
                        input.originalIndex(),
                        input.conversationId(),
                        msg.getSenderId(),
                        msg.getClientMsgId(),
                        msg.getServerMsgId(),
                        seq,
                        sendTime,
                        input.candidateMembershipVersion(),
                        input.payloadFingerprint(),
                        HistoryCommitStatus.NEWLY_COMMITTED,
                        slot);
                byIdentity.put(input.identity(), committed);
                out.add(committed);
            }
            return out;
        }
    }
}
