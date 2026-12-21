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
import com.cheeseocean.im.common.core.history.HistoryIdentityConflictException;
import com.cheeseocean.im.common.core.history.HistoryIntegrityException;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.cheeseocean.im.common.core.queue.BatchMessageProcessingException;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.send.MessageSendFingerprint;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.store.idempotency.ingress.IngressMessageInboxStore;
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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P0-04 / C1 幂等与冲突隔离测试：覆盖 Redis 丢失后带新鲜时间戳重放、动态策略漂移、
 * 事务回滚后健康前缀重提交与冲突精准隔离、可重试存储异常以及已撤回/已过期重放。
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
        InMemoryIngressInbox inbox = new InMemoryIngressInbox();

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
                inbox,
                historyRepo,
                false);
        ReflectionTestUtils.setField(listener, "conversationService", mock(ConversationService.class));

        // 模拟 send-inbox 与 ingress-inbox 均过期/丢失后，网关重新受理并打上当前新鲜 sendTime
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
        InMemoryIngressInbox inbox = new InMemoryIngressInbox();

        IngressEventListener listener = new IngressEventListener(
                new IngressPostCommitFanoutCoordinator(
                        new MessageProducer(queue, new ObjectMapper(), 786432),
                        new GroupFanoutPlanner(200, 10, 524288)),
                mock(GroupMembershipFacade.class),
                new DefaultMessagePolicyEngine(),
                state,
                writer,
                inbox,
                historyRepo,
                false);
        ReflectionTestUtils.setField(listener, "conversationService", mock(ConversationService.class));

        long t0 = System.currentTimeMillis() - 10_000L;
        Message first = privateMessage("msg_same_1", "cli-same-1", "A", "B", "hello", t0, true);
        listener.onMessage(List.of(first));

        // 模拟网关 send-inbox 淘汰后重试，生成更新的 sendTime，且接收方开启免打扰改变了 needOfflinePush
        Message retry = privateMessage("msg_same_1", "cli-same-1", "A", "B", "hello", t0 + 9_000L, false);
        retry.setGatewayRecvAtMs(t0 + 9_000L);
        listener.onMessage(List.of(retry));

        assertEquals(1, historyRepo.commitCallCount);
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
        InMemoryIngressInbox inbox = new InMemoryIngressInbox();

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
                inbox,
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
        // 整批回滚后仅健康前缀被重新提交并投递，后缀不得被提交或完成。
        assertEquals(List.of("msg_prefix_ok"), delivered.stream().map(Message::getServerMsgId).toList());
        assertEquals(1L, historyRepo.findCommittedMaxSeq("s:C:D"));
        assertEquals(0L, historyRepo.findCommittedMaxSeq("s:E:F"));
        assertTrue(inbox.isCompleted(prefixHealthy));
        assertTrue(inbox.isReleased(trailingHealthy));
    }

    @Test
    void transientHistoryDbErrorShouldStayRetryableAndNeverBeClassifiedAsBadMessage() {
        QueueAdapter queue = mock(QueueAdapter.class);
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        when(historyRepo.commitBatch(anyList()))
                .thenThrow(new HistoryIntegrityException(0, "s:OK:0", "cli-ok-0", "corrupt slot/mapping"))
                .thenThrow(new IllegalStateException("database connection pool exhausted"));

        InMemoryIngressInbox inbox = new InMemoryIngressInbox();
        IngressEventListener listener = new IngressEventListener(
                new IngressPostCommitFanoutCoordinator(
                        new MessageProducer(queue, new ObjectMapper(), 786432),
                        new GroupFanoutPlanner(200, 10, 524288)),
                mock(GroupMembershipFacade.class),
                new DefaultMessagePolicyEngine(),
                mock(ConversationStateStore.class),
                mock(UserMaxSeqPersistenceWriter.class),
                inbox,
                historyRepo,
                true);

        Message ok0 = privateMessage("srv-ok-0", "cli-ok-0", "u1", "u2", "body", 1000L, true);
        HistoryIntegrityException integrityEx = assertThrows(
                HistoryIntegrityException.class,
                () -> listener.onMessage(List.of(ok0)));
        assertNull(BatchMessageProcessingException.unwrap(integrityEx));
        assertTrue(inbox.isReleased(ok0));

        IllegalStateException dbEx = assertThrows(
                IllegalStateException.class,
                () -> listener.onMessage(List.of(ok0)));
        assertNull(BatchMessageProcessingException.unwrap(dbEx));
        assertEquals("database connection pool exhausted", dbEx.getMessage());
        assertTrue(inbox.isReleased(ok0));
    }

    @Test
    void adminRedriveWithDifferentServerMsgIdButSameBusinessIdentityShouldRecoverOriginalIdentityAndSeq() {
        QueueAdapter queue = mock(QueueAdapter.class);
        ConversationStateStore state = mock(ConversationStateStore.class);
        UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        InMemoryHistoryCommitRepo historyRepo = new InMemoryHistoryCommitRepo();
        InMemoryIngressInbox inbox = new InMemoryIngressInbox();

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
                inbox,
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

    private static final class InMemoryHistoryCommitRepo implements MessageHistoryRepository {
        final Map<ClientMessageIdentity, HistoryCommitResult> byIdentity = new LinkedHashMap<>();
        final Map<String, AtomicLong> maxSeqByConv = new LinkedHashMap<>();
        int commitCallCount = 0;

        void seedPersisted(String convId, long seq, Message message) {
            String fp = MessageSendFingerprint.resolvePayloadFingerprint(message);
            MessageSlot slot = toSlot(message, seq);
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
            for (HistoryCommitInput input : inputs) {
                HistoryCommitResult existing = byIdentity.get(input.identity());
                if (existing != null && !Objects.equals(existing.payloadFingerprint(), input.payloadFingerprint())) {
                    throw new HistoryIdentityConflictException(
                            input.originalIndex(), "Conflicting payloadFingerprint");
                }
            }
            List<HistoryCommitResult> out = new ArrayList<>(inputs.size());
            for (HistoryCommitInput input : inputs) {
                HistoryCommitResult existing = byIdentity.get(input.identity());
                if (existing != null) {
                    out.add(new HistoryCommitResult(
                            input.originalIndex(),
                            existing.conversationId(),
                            existing.senderId(),
                            existing.clientMsgId(),
                            existing.serverMsgId(),
                            existing.seq(),
                            existing.sendTime(),
                            existing.membershipVersion(),
                            existing.payloadFingerprint(),
                            HistoryCommitStatus.REPLAYED_EXISTING,
                            existing.snapshot()));
                    continue;
                }
                long seq = maxSeqByConv.computeIfAbsent(input.conversationId(), ignored -> new AtomicLong(0L))
                        .incrementAndGet();
                Message msg = input.message();
                long sendTime = msg.getSendTime() == null ? 0L : msg.getSendTime();
                MessageSlot slot = toSlot(msg, seq);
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

        @Override
        public synchronized long findCommittedMaxSeq(String conversationId) {
            AtomicLong max = maxSeqByConv.get(conversationId);
            return max == null ? 0L : max.get();
        }

        @Override
        public List<MessageSlot> findRecentMessages(String conversationId, int limit) {
            return List.of();
        }

        @Override
        public MessageRangeSlice findMessagesBySeqRange(String conversationId, long beginSeq, long endSeq, int limit) {
            return new MessageRangeSlice(List.of(), endSeq, true, 0);
        }

        @Override
        public MessageSlot findSlot(String conversationId, long seq) {
            return null;
        }

        @Override
        public com.cheeseocean.im.common.core.history.model.AttachmentMetadata findAttachmentMetadata(String attachmentId) {
            return null;
        }

        @Override
        public List<com.cheeseocean.im.common.core.history.model.MessageMutation> findRevokedMutations(List<String> serverMsgIds) {
            return List.of();
        }

        @Override
        public com.cheeseocean.im.common.core.history.model.MessageIdMapping findMappingByServerMessageId(String serverMsgId) {
            return null;
        }

        @Override
        public com.cheeseocean.im.common.core.history.model.MessageMutation findMutationById(String mutationId) {
            return null;
        }

        @Override
        public com.cheeseocean.im.common.core.history.model.MessageMutation upsertMutation(
                com.cheeseocean.im.common.core.history.model.MessageMutation mutation) {
            return mutation;
        }

        @Override
        public List<com.cheeseocean.im.common.core.history.model.MessageMutation> findMutationsAfter(
                String conversationId, java.time.Instant afterCreatedAt, String afterMutationId, int limit) {
            return List.of();
        }

        private static MessageSlot toSlot(Message msg, long seq) {
            MessageSlot slot = new MessageSlot();
            slot.setSeq(seq);
            slot.setClientMsgId(msg.getClientMsgId());
            slot.setServerMsgId(msg.getServerMsgId());
            slot.setSenderId(msg.getSenderId());
            slot.setReceiverId(msg.getReceiverId());
            slot.setGroupId(msg.getGroupId());
            slot.setSessionType(msg.getChatType() == null ? null : msg.getChatType().getCode());
            slot.setContentType(msg.getContentType() == null ? null : msg.getContentType().getCode());
            slot.setContent(msg.getContent());
            slot.setSendTime(msg.getSendTime());
            slot.setCreateTime(msg.getCreateTime());
            slot.setOptions(msg.getOptions());
            return slot;
        }
    }

    private static final class InMemoryIngressInbox implements IngressMessageInboxStore {
        private final Map<String, State> states = new HashMap<>();

        @Override
        public List<Claim> claimBatch(List<ClaimRequest> requests, String ownerToken, long nowMillis) {
            List<Claim> out = new ArrayList<>(requests.size());
            for (ClaimRequest req : requests) {
                State st = states.computeIfAbsent(req.key(), ignored -> new State(req.payloadFingerprint()));
                if (!st.fingerprint.equals(req.payloadFingerprint())) {
                    out.add(new Claim(req.key(), ClaimStatus.CONFLICT, nowMillis + 30_000L));
                } else if (st.completed) {
                    out.add(new Claim(req.key(), ClaimStatus.COMPLETED, 0L));
                } else if (st.owner == null || ownerToken.equals(st.owner)) {
                    st.owner = ownerToken;
                    out.add(new Claim(req.key(), ClaimStatus.ACQUIRED, nowMillis + 30_000L));
                } else {
                    out.add(new Claim(req.key(), ClaimStatus.IN_PROGRESS, nowMillis + 30_000L));
                }
            }
            return out;
        }

        @Override
        public void completeBatch(List<String> keys, String ownerToken) {
            for (String key : keys) {
                State st = states.get(key);
                if (st != null) {
                    st.completed = true;
                    st.owner = null;
                }
            }
        }

        @Override
        public void releaseBatch(List<String> keys, String ownerToken) {
            for (String key : keys) {
                State st = states.get(key);
                if (st != null && ownerToken.equals(st.owner)) {
                    st.owner = null;
                }
            }
        }

        boolean isCompleted(Message message) {
            State st = states.get(key(message));
            return st != null && st.completed;
        }

        boolean isReleased(Message message) {
            State st = states.get(key(message));
            return st == null || (!st.completed && st.owner == null);
        }

        private static String key(Message message) {
            return com.cheeseocean.im.common.core.constants.RedisKeys.ingressMessageInbox(
                    MessageSendFingerprint.serverMessageIdHash(message.getServerMsgId()));
        }

        private static final class State {
            final String fingerprint;
            String owner;
            boolean completed;

            State(String fingerprint) {
                this.fingerprint = fingerprint;
            }
        }
    }
}
