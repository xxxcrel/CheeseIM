package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.event.HistoryEvent;
import com.cheeseocean.im.common.api.protocol.ProtoHistoryEventMapper;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.history.HistoryIdentityConflictException;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.cheeseocean.im.common.core.queue.BatchMessageProcessingException;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.send.MessageSendFingerprint;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.store.idempotency.ingress.IngressMessageInboxStore;
import com.cheeseocean.im.common.core.store.sequence.SequenceRange;
import com.cheeseocean.im.postmaster.history.BlockHistoryPersistenceService;
import com.cheeseocean.im.postmaster.sender.HistoryEventProducer;
import com.cheeseocean.im.postmaster.sender.MessageProducer;
import com.cheeseocean.im.postmaster.service.ConversationSeqService;
import com.cheeseocean.im.postmaster.service.DefaultMessagePolicyEngine;
import com.cheeseocean.im.postmaster.service.GroupFanoutPlanner;
import com.cheeseocean.im.postmaster.service.GroupMembershipFacade;
import com.cheeseocean.im.postmaster.service.UserMaxSeqPersistenceWriter;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P0-04 反例测试：覆盖入站过期重放（带新鲜 sendTime）、热重试时间戳/动态策略漂移、
 * 落库后异内容冲突隔离、以及历史微批单条映射冲突不连坐健康事件。
 *
 * @author xxxcrel
 */
class P004IngressAndHistoryIdempotencyTest {

    @Test
    void freshSendTimeReplayAfterRedisLossShouldRecoverPersistedSeqWithoutAllocatingSecondSeq() {
        QueueAdapter queue = mock(QueueAdapter.class);
        ConversationSeqService seqs = mock(ConversationSeqService.class);
        ConversationStateStore state = mock(ConversationStateStore.class);
        UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        InMemoryIngressInbox inbox = new InMemoryIngressInbox();

        String serverMsgId = "msg_stable_901";
        MessageIdMapping existing = new MessageIdMapping();
        existing.setConversationId("s:A:B");
        existing.setSenderId("A");
        existing.setClientMsgId("cli-901");
        existing.setServerMsgId(serverMsgId);
        existing.setSeq(42L);
        existing.setSendTime(1_000_000L);

        MessageSlot persistedSlot = new MessageSlot();
        persistedSlot.setSeq(42L);
        persistedSlot.setServerMsgId(serverMsgId);
        persistedSlot.setSenderId("A");
        persistedSlot.setReceiverId("B");
        persistedSlot.setSessionType(ChatType.PRIVATE.getCode());
        persistedSlot.setContentType(ContentType.TEXT.getCode());
        persistedSlot.setContent("hello-901".getBytes(StandardCharsets.UTF_8));

        when(historyRepo.findMappingsByServerMessageIds(anyList())).thenReturn(Map.of(serverMsgId, existing));
        when(historyRepo.findMappingsByClientIdentities(any())).thenReturn(Map.of());
        when(historyRepo.findSlotsBatch(any())).thenReturn(
                Map.of(new MessageHistoryRepository.ConversationSeqKey("s:A:B", 42L), persistedSlot));

        IngressEventListener listener = new IngressEventListener(
                new MessageProducer(queue), new HistoryEventProducer(queue),
                mock(GroupMembershipFacade.class), seqs, new DefaultMessagePolicyEngine(),
                new GroupFanoutPlanner(200, 10, 524288), state, writer, inbox,
                historyRepo);
        ReflectionTestUtils.setField(listener, "conversationService", mock(ConversationService.class));

        // 模拟 send-inbox 与 ingress-inbox 均过期/丢失后，网关重新受理并打上当前新鲜 sendTime
        Message replayWithFreshSendTime = privateMessage(serverMsgId, "cli-901", "A", "B", "hello-901",
                System.currentTimeMillis(), true);
        listener.onMessage(List.of(replayWithFreshSendTime));

        assertEquals(42L, replayWithFreshSendTime.getSeq(),
                "即使 sendTime 为当前新鲜时间，也必须恢复已落盘 seq=42 而非新分配 seq");
        verify(seqs, never()).allocateBatch(anyString(), anyInt());
        verify(seqs, never()).allocateBatch(anyMap());
    }

    @Test
    void sameContentRetryWithNewerSendTimeAndChangedOfflinePushShouldNotTriggerFalseConflict() {
        QueueAdapter queue = mock(QueueAdapter.class);
        ConversationSeqService seqs = mock(ConversationSeqService.class);
        when(seqs.allocateBatch("s:A:B", 1))
                .thenReturn(new ConversationSeqService.SeqBatch(new SequenceRange(1L, 1L)));
        ConversationStateStore state = mock(ConversationStateStore.class);
        UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        InMemoryIngressInbox inbox = new InMemoryIngressInbox();

        IngressEventListener listener = new IngressEventListener(
                new MessageProducer(queue), new HistoryEventProducer(queue),
                mock(GroupMembershipFacade.class), seqs, new DefaultMessagePolicyEngine(),
                new GroupFanoutPlanner(200, 10, 524288), state, writer, inbox,
                historyRepo);
        ReflectionTestUtils.setField(listener, "conversationService", mock(ConversationService.class));

        long t0 = System.currentTimeMillis() - 10_000L;
        Message first = privateMessage("msg_same_1", "cli-same-1", "A", "B", "hello", t0, true);
        listener.onMessage(List.of(first));

        // 模拟网关 send-inbox 淘汰后重试，生成更新的 sendTime，且接收方开启免打扰改变了 needOfflinePush
        Message retry = privateMessage("msg_same_1", "cli-same-1", "A", "B", "hello", t0 + 9_000L, false);
        retry.setGatewayRecvAtMs(t0 + 9_000L);
        listener.onMessage(List.of(retry));

        // 应直接按 COMPLETED 幂等收敛，不得抛 CONFLICT，也不得再次分配 seq 或再次投递
        verify(seqs, org.mockito.Mockito.times(1)).allocateBatch("s:A:B", 1);
    }

    @Test
    void conflictingContentAfterRedisExpiryShouldIsolateOnlyBadMessageAndFinishHealthyPrefix() {
        QueueAdapter queue = mock(QueueAdapter.class);
        ConversationSeqService seqs = mock(ConversationSeqService.class);
        AtomicLong seqCounter = new AtomicLong(1L);
        when(seqs.allocateBatch(anyString(), anyInt())).thenAnswer(inv -> {
            int count = inv.getArgument(1);
            long start = seqCounter.getAndAdd(count);
            return new ConversationSeqService.SeqBatch(new SequenceRange(start, start + count - 1));
        });
        ConversationStateStore state = mock(ConversationStateStore.class);
        UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        InMemoryIngressInbox inbox = new InMemoryIngressInbox();

        String conflictId = "msg_conflict_after_ttl";
        MessageIdMapping existing = new MessageIdMapping();
        existing.setConversationId("s:A:B");
        existing.setSenderId("A");
        existing.setClientMsgId("cli-c1");
        existing.setServerMsgId(conflictId);
        existing.setSeq(42L);
        existing.setSendTime(1_000_000L);

        MessageSlot persistedSlot = new MessageSlot();
        persistedSlot.setSeq(42L);
        persistedSlot.setServerMsgId(conflictId);
        persistedSlot.setSenderId("A");
        persistedSlot.setReceiverId("B");
        persistedSlot.setSessionType(ChatType.PRIVATE.getCode());
        persistedSlot.setContentType(ContentType.TEXT.getCode());
        persistedSlot.setContent("original-body".getBytes(StandardCharsets.UTF_8));

        when(historyRepo.findMappingsByServerMessageIds(anyList())).thenReturn(Map.of(conflictId, existing));
        when(historyRepo.findMappingsByClientIdentities(any())).thenReturn(Map.of());
        when(historyRepo.findSlotsBatch(any())).thenReturn(
                Map.of(new MessageHistoryRepository.ConversationSeqKey("s:A:B", 42L), persistedSlot));

        IngressEventListener listener = new IngressEventListener(
                new MessageProducer(queue), new HistoryEventProducer(queue),
                mock(GroupMembershipFacade.class), seqs, new DefaultMessagePolicyEngine(),
                new GroupFanoutPlanner(200, 10, 524288), state, writer, inbox,
                historyRepo);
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
        // 前序健康消息必须先落历史并投递
        verify(queue).send(eq(TopicNames.HISTORY), eq("s:C:D"), any(byte[].class));
        // 冲突消息不得发历史/投递
        verify(queue, never()).send(eq(TopicNames.HISTORY), eq("s:A:B"), any(byte[].class));
    }

    @Test
    void historyBatchMappingConflictShouldPersistHealthyPrefixAndIsolateOnlyConflictingEvent() {
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        List<String> persistedConvs = new ArrayList<>();

        // 模拟：整批事务遇到 event1 确定性映射冲突回滚；单独落库时 event0 成功、event1 抛出 HistoryIdentityConflictException
        doAnswer(inv -> {
            List<HistoryEvent> batch = inv.getArgument(0);
            for (HistoryEvent event : batch) {
                if ("s:BAD:CONFLICT".equals(event.getConversationId())) {
                    throw new HistoryIdentityConflictException("Conflicting message_id_mapping identity");
                }
            }
            for (HistoryEvent event : batch) {
                persistedConvs.add(event.getConversationId());
            }
            return null;
        }).when(historyRepo).persistBatch(anyList());
        doAnswer(inv -> {
            HistoryEvent event = inv.getArgument(0);
            if ("s:BAD:CONFLICT".equals(event.getConversationId())) {
                throw new HistoryIdentityConflictException("Conflicting message_id_mapping identity");
            }
            persistedConvs.add(event.getConversationId());
            return null;
        }).when(historyRepo).persist(any(HistoryEvent.class));

        BlockHistoryPersistenceService persistenceService =
                new BlockHistoryPersistenceService(historyRepo);
        ReflectionTestUtils.setField(persistenceService, "conversationStateStore", stateStore);
        HistoryEventListener listener = new HistoryEventListener(persistenceService);

        byte[] ok0 = ProtoHistoryEventMapper.toProto(historyEvent("s:OK:0", 1L, "srv-ok-0")).toByteArray();
        byte[] bad1 = ProtoHistoryEventMapper.toProto(historyEvent("s:BAD:CONFLICT", 2L, "srv-bad-1")).toByteArray();
        byte[] ok2 = ProtoHistoryEventMapper.toProto(historyEvent("s:OK:2", 3L, "srv-ok-2")).toByteArray();

        BatchMessageProcessingException ex = assertThrows(
                BatchMessageProcessingException.class,
                () -> listener.onBatch(List.of(ok0, bad1, ok2)));

        assertEquals(1, ex.getFailedIndex(), "历史微批必须精准报告首个确定性映射冲突事件下标 1");
        assertTrue(ex.isNonRetryable());
        assertEquals(List.of("s:OK:0"), persistedConvs, "前序健康历史事件必须已独立持久化");
        verify(stateStore).advanceConversationDurableSeqBatch(Map.of("s:OK:0", 1L));
    }

    @Test
    void historyBatchTransientDbErrorShouldStayRetryableAndNeverBeClassifiedAsBadMessage() {
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        doAnswer(inv -> {
            throw new IllegalStateException("database connection pool exhausted");
        }).when(historyRepo).persistBatch(anyList());

        HistoryEventListener listener = new HistoryEventListener(new BlockHistoryPersistenceService(historyRepo));
        byte[] ok0 = ProtoHistoryEventMapper.toProto(historyEvent("s:OK:0", 1L, "srv-ok-0")).toByteArray();

        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> listener.onBatch(List.of(ok0)));
        assertEquals("database connection pool exhausted", ex.getMessage());
        verify(historyRepo, never()).persist(any(HistoryEvent.class));
    }

    @Test
    void adminRedriveWithDifferentServerMsgIdButSameBusinessIdentityShouldRecoverOriginalIdentityAndSeq() {
        QueueAdapter queue = mock(QueueAdapter.class);
        ConversationSeqService seqs = mock(ConversationSeqService.class);
        ConversationStateStore state = mock(ConversationStateStore.class);
        UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        InMemoryIngressInbox inbox = new InMemoryIngressInbox();

        MessageIdMapping existing = new MessageIdMapping();
        existing.setConversationId("s:A:B");
        existing.setSenderId("A");
        existing.setClientMsgId("cli-redrive-1");
        existing.setServerMsgId("msg_original_stable");
        existing.setSeq(77L);
        existing.setSendTime(1_000_000L);

        MessageSlot persistedSlot = new MessageSlot();
        persistedSlot.setSeq(77L);
        persistedSlot.setServerMsgId("msg_original_stable");
        persistedSlot.setSenderId("A");
        persistedSlot.setReceiverId("B");
        persistedSlot.setSessionType(ChatType.PRIVATE.getCode());
        persistedSlot.setContentType(ContentType.TEXT.getCode());
        persistedSlot.setContent("redrive-body".getBytes(StandardCharsets.UTF_8));

        var identity = new MessageHistoryRepository.ClientMessageIdentity("s:A:B", "A", "cli-redrive-1");
        when(historyRepo.findMappingsByServerMessageIds(anyList())).thenReturn(Map.of());
        when(historyRepo.findMappingsByClientIdentities(any())).thenReturn(Map.of(identity, existing));
        when(historyRepo.findSlotsBatch(any())).thenReturn(
                Map.of(new MessageHistoryRepository.ConversationSeqKey("s:A:B", 77L), persistedSlot));

        IngressEventListener listener = new IngressEventListener(
                new MessageProducer(queue), new HistoryEventProducer(queue),
                mock(GroupMembershipFacade.class), seqs, new DefaultMessagePolicyEngine(),
                new GroupFanoutPlanner(200, 10, 524288), state, writer, inbox,
                historyRepo);
        ReflectionTestUtils.setField(listener, "conversationService", mock(ConversationService.class));

        // 模拟管理重放携带不同 serverMsgId 但相同业务三元组与相同正文
        Message redrive = privateMessage("msg_redrive_temp", "cli-redrive-1", "A", "B",
                "redrive-body", System.currentTimeMillis(), true);
        listener.onMessage(List.of(redrive));

        assertEquals("msg_original_stable", redrive.getServerMsgId(), "重放必须复原首次 serverMsgId");
        assertEquals(77L, redrive.getSeq(), "重放必须复用已绑定 seq=77");
        assertEquals(1_000_000L, redrive.getSendTime(), "重放必须复原首次 sendTime");
        verify(seqs, never()).allocateBatch(anyString(), anyInt());
        verify(seqs, never()).allocateBatch(anyMap());
    }

    private static HistoryEvent historyEvent(String convId, long seq, String serverMsgId) {
        Message msg = privateMessage(serverMsgId, "cli-" + serverMsgId, "u1", "u2", "body-" + seq, 1000L, true);
        msg.setSeq(seq);
        HistoryEvent event = new HistoryEvent();
        event.setConversationId(convId);
        event.setBeginSeq(seq);
        event.setEndSeq(seq);
        event.setMessages(List.of(msg));
        return event;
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

    private static final class InMemoryIngressInbox implements IngressMessageInboxStore {
        private final Map<String, State> states = new HashMap<>();

        @Override
        public List<Claim> claimBatch(List<ClaimRequest> requests, String ownerToken, long nowMillis) {
            List<Claim> out = new ArrayList<>(requests.size());
            for (ClaimRequest req : requests) {
                State st = states.computeIfAbsent(req.key(), ignored -> new State(req.payloadFingerprint()));
                if (!st.fingerprint.equals(req.payloadFingerprint())) {
                    out.add(new Claim(req.key(), ClaimStatus.CONFLICT, st.seq, nowMillis + 30_000L));
                } else if (st.completed) {
                    out.add(new Claim(req.key(), ClaimStatus.COMPLETED, st.seq, 0L));
                } else if (st.owner == null || ownerToken.equals(st.owner)) {
                    st.owner = ownerToken;
                    out.add(new Claim(req.key(), ClaimStatus.ACQUIRED, st.seq, nowMillis + 30_000L));
                } else {
                    out.add(new Claim(req.key(), ClaimStatus.IN_PROGRESS, st.seq, nowMillis + 30_000L));
                }
            }
            return out;
        }

        @Override
        public Map<String, Long> bindSequences(List<SequenceBinding> bindings, String ownerToken) {
            Map<String, Long> res = new LinkedHashMap<>();
            for (SequenceBinding b : bindings) {
                State st = states.get(b.key());
                if (st.seq <= 0L) {
                    st.seq = b.proposedSeq();
                }
                res.put(b.key(), st.seq);
            }
            return res;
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

        private static final class State {
            final String fingerprint;
            String owner;
            long seq;
            boolean completed;

            State(String fingerprint) {
                this.fingerprint = fingerprint;
            }
        }
    }
}
