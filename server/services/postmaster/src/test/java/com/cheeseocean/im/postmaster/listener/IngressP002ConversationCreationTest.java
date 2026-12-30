package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dto.conversation.EnsureSingleConversationRequest;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.GroupSendPermissionCode;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.event.GroupFanoutEvent;
import com.cheeseocean.im.common.api.group.GroupFanoutReceivePermissionResult;
import com.cheeseocean.im.common.api.group.GroupMemberPage;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionDecision;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionResult;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.history.HistoryCommitInput;
import com.cheeseocean.im.common.core.history.HistoryCommitResult;
import com.cheeseocean.im.common.core.history.HistoryCommitStatus;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.postmaster.delivery.OnlineDeliveryDispatcher;
import com.cheeseocean.im.postmaster.sender.MessageProducer;
import com.cheeseocean.im.postmaster.service.DefaultMessagePolicyEngine;
import com.cheeseocean.im.postmaster.service.GroupFanoutPlanner;
import com.cheeseocean.im.postmaster.service.GroupMembershipFacade;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 单聊首条建行（{@code seq == 1}）与热路径/普通群零视图 RPC 约束测试。
 *
 * @author xxxcrel
 */
class IngressP002ConversationCreationTest {

    @Test
    @SuppressWarnings("unchecked")
    void singleChatCallsEnsureOnlyOnSeq1AndZeroRpcOnSubsequentMessages() {
        Harness h = new Harness();

        Message m1 = privateMessage("srv-1", "u1", "u2");
        Message m2 = privateMessage("srv-2", "u1", "u2");
        h.ingressListener.onMessage(List.of(m1));
        h.ingressListener.onMessage(List.of(m2));

        assertEquals(1L, m1.getSeq());
        assertEquals(2L, m2.getSeq());

        ArgumentCaptor<List<EnsureSingleConversationRequest>> captor = ArgumentCaptor.forClass(List.class);
        verify(h.conversationService, times(1)).ensureSingleChatConversations(captor.capture());
        assertEquals(1, captor.getValue().size());
        assertEquals("s:u1:u2", captor.getValue().get(0).getConversationId());
        assertEquals(1L, captor.getValue().get(0).getTriggerSeq());
    }

    @Test
    void normalGroupIngressAndFanoutMakeZeroConversationServiceRpcs() {
        Harness h = new Harness();

        Message g1 = groupMessage("srv-g1", "u1", "crew");
        h.ingressListener.onMessage(List.of(g1));
        assertEquals(1, h.emittedFanouts.size());
        h.emittedFanouts.forEach(h.fanoutListener::handle);

        verifyNoInteractions(h.conversationService);
    }

    @Test
    @SuppressWarnings("unchecked")
    void replayedRevokedSeq1StillTriggersEnsureSingleConversationBeforeSeq2() {
        QueueAdapter queue = mock(QueueAdapter.class);
        GroupMembershipFacade membership = mock(GroupMembershipFacade.class);
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        OnlineDeliveryDispatcher dispatcher = mock(OnlineDeliveryDispatcher.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ConversationService conversationService = mock(ConversationService.class);
        ObjectMapper mapper = new ObjectMapper();

        AtomicLong ensureAttempts = new AtomicLong(0L);
        when(conversationService.ensureSingleChatConversations(anyList())).thenAnswer(inv -> {
            if (ensureAttempts.incrementAndGet() == 1L) {
                throw new RuntimeException("ensure rpc transient failure");
            }
            List<EnsureSingleConversationRequest> reqs = inv.getArgument(0);
            return reqs.stream().map(EnsureSingleConversationRequest::getConversationId)
                    .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
        });

        Map<String, Long> committedSeqByMsg = new ConcurrentHashMap<>();
        java.util.Set<String> revokedMsgIds = ConcurrentHashMap.newKeySet();
        AtomicLong seqGen = new AtomicLong(0L);
        when(historyRepo.commitBatch(anyList())).thenAnswer(inv -> {
            List<HistoryCommitInput> inputs = inv.getArgument(0);
            List<HistoryCommitResult> results = new ArrayList<>(inputs.size());
            for (HistoryCommitInput in : inputs) {
                String serverMsgId = in.message().getServerMsgId();
                Long existing = committedSeqByMsg.get(serverMsgId);
                long seq = existing != null ? existing : seqGen.incrementAndGet();
                committedSeqByMsg.putIfAbsent(serverMsgId, seq);
                HistoryCommitStatus status = existing == null
                        ? HistoryCommitStatus.NEWLY_COMMITTED
                        : (revokedMsgIds.contains(serverMsgId)
                                ? HistoryCommitStatus.REPLAYED_REVOKED
                                : HistoryCommitStatus.REPLAYED_EXISTING);
                results.add(new HistoryCommitResult(
                        in.originalIndex(),
                        in.conversationId(),
                        in.message().getSenderId(),
                        in.message().getClientMsgId(),
                        serverMsgId,
                        seq,
                        1_735_000_000_000L,
                        0L,
                        in.payloadFingerprint(),
                        status,
                        null));
            }
            return results;
        });

        IngressEventListener listener = new IngressEventListener(
                new IngressPostCommitFanoutCoordinator(
                        new MessageProducer(queue, mapper, dispatcher, 524_288),
                        new GroupFanoutPlanner(200, 10, 524_288)),
                membership,
                new DefaultMessagePolicyEngine(),
                stateStore,
                historyRepo,
                true);
        ReflectionTestUtils.setField(listener, "conversationService", conversationService);

        // 1. seq=1 首次提交，ensure 瞬态失败抛出异常。
        Message m1 = privateMessage("srv-1", "u1", "u2");
        org.junit.jupiter.api.Assertions.assertThrows(
                RuntimeException.class, () -> listener.onMessage(List.of(m1)));
        assertEquals(1L, m1.getSeq());

        // 2. 消息被撤回后重放，命中 REPLAYED_REVOKED 仍必须触发 ensure 补建会话视图。
        revokedMsgIds.add("srv-1");
        Message m1Replay = privateMessage("srv-1", "u1", "u2");
        listener.onMessage(List.of(m1Replay));
        assertEquals(1L, m1Replay.getSeq());
        verify(dispatcher, times(0)).deliverBatchAsync(anyList());

        // 3. seq=2 正常发送，不再调用 ensure。
        Message m2 = privateMessage("srv-2", "u1", "u2");
        listener.onMessage(List.of(m2));
        assertEquals(2L, m2.getSeq());

        ArgumentCaptor<List<EnsureSingleConversationRequest>> captor = ArgumentCaptor.forClass(List.class);
        verify(conversationService, times(2)).ensureSingleChatConversations(captor.capture());
        assertEquals("s:u1:u2", captor.getAllValues().get(1).get(0).getConversationId());
        assertEquals(1L, captor.getAllValues().get(1).get(0).getTriggerSeq());
    }

    private static Message privateMessage(String serverMsgId, String senderId, String receiverId) {
        Message msg = new Message();
        msg.setServerMsgId(serverMsgId);
        msg.setClientMsgId("c-" + serverMsgId);
        msg.setChatType(ChatType.PRIVATE);
        msg.setContentType(ContentType.TEXT);
        msg.setSenderId(senderId);
        msg.setReceiverId(receiverId);
        msg.setContent("hello".getBytes());
        msg.setSendTime(1_735_000_000_000L);
        msg.setCreateTime(1_735_000_000_000L);
        return msg;
    }

    private static Message groupMessage(String serverMsgId, String senderId, String groupId) {
        Message msg = new Message();
        msg.setServerMsgId(serverMsgId);
        msg.setClientMsgId("c-" + serverMsgId);
        msg.setChatType(ChatType.GROUP);
        msg.setContentType(ContentType.TEXT);
        msg.setSenderId(senderId);
        msg.setGroupId(groupId);
        msg.setContent("hi group".getBytes());
        msg.setSendTime(1_735_000_000_000L);
        msg.setCreateTime(1_735_000_000_000L);
        return msg;
    }

    private static final class Harness {
        final ConversationService conversationService = mock(ConversationService.class);
        final List<GroupFanoutEvent> emittedFanouts = new ArrayList<>();
        final IngressEventListener ingressListener;
        final GroupFanoutEventListener fanoutListener;

        Harness() {
            QueueAdapter queue = mock(QueueAdapter.class);
            GroupMembershipFacade membership = mock(GroupMembershipFacade.class);
            MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
            OnlineDeliveryDispatcher dispatcher = mock(OnlineDeliveryDispatcher.class);
            ConversationStateStore stateStore = mock(ConversationStateStore.class);
            ObjectMapper mapper = new ObjectMapper();
            Map<String, AtomicLong> seqByConv = new ConcurrentHashMap<>();

            when(conversationService.ensureSingleChatConversations(anyList())).thenAnswer(inv -> {
                List<EnsureSingleConversationRequest> reqs = inv.getArgument(0);
                return reqs.stream().map(EnsureSingleConversationRequest::getConversationId)
                        .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
            });

            when(historyRepo.commitBatch(anyList())).thenAnswer(inv -> {
                List<HistoryCommitInput> inputs = inv.getArgument(0);
                List<HistoryCommitResult> results = new ArrayList<>(inputs.size());
                for (HistoryCommitInput in : inputs) {
                    long seq = seqByConv.computeIfAbsent(in.conversationId(), k -> new AtomicLong(0L))
                            .incrementAndGet();
                    results.add(new HistoryCommitResult(
                            in.originalIndex(),
                            in.conversationId(),
                            in.message().getSenderId(),
                            in.message().getClientMsgId(),
                            in.message().getServerMsgId(),
                            seq,
                            1_735_000_000_000L,
                            in.candidateMembershipVersion(),
                            in.payloadFingerprint(),
                            HistoryCommitStatus.NEWLY_COMMITTED,
                            null));
                }
                return results;
            });

            GroupMessageSendPermissionResult sendPermResult = new GroupMessageSendPermissionResult();
            sendPermResult.setGroupId("crew");
            sendPermResult.setGroupType(GroupTypeEnum.NORMAL_GROUP);
            sendPermResult.setMembershipVersion(1L);
            sendPermResult.setDecisions(List.of(GroupMessageSendPermissionDecision.of(
                    "u1", GroupSendPermissionCode.ALLOWED, 0L)));
            when(membership.checkSendPermissions(eq("crew"), anyList())).thenReturn(sendPermResult);

            GroupMemberPage page = new GroupMemberPage();
            page.setUserIds(List.of("u1", "u2"));
            when(membership.loadGroupMembersPage(eq("crew"), eq(1L), anyLong(), anyString(), anyString(), anyInt()))
                    .thenReturn(page);
            when(membership.checkFanoutReceivePermissions(eq("crew"), eq(1L), anyList()))
                    .thenReturn(new GroupFanoutReceivePermissionResult(1L, List.of("u1", "u2")));

            doAnswer(inv -> {
                byte[] payload = inv.getArgument(2);
                emittedFanouts.add(mapper.readValue(payload, GroupFanoutEvent.class));
                return null;
            }).when(queue).send(eq(TopicNames.GROUP_FANOUT), anyString(), any(byte[].class));

            doAnswer(inv -> {
                List<com.cheeseocean.im.common.core.queue.KeyedMessage<byte[]>> msgs = inv.getArgument(1);
                for (var km : msgs) {
                    emittedFanouts.add(mapper.readValue(km.payload(), GroupFanoutEvent.class));
                }
                return null;
            }).when(queue).sendBatch(eq(TopicNames.GROUP_FANOUT), anyList());

            GroupFanoutPlanner planner = new GroupFanoutPlanner(200, 10, 524_288);
            MessageProducer producer = new MessageProducer(queue, mapper, dispatcher, 524_288);
            IngressPostCommitFanoutCoordinator fanoutCoordinator =
                    new IngressPostCommitFanoutCoordinator(producer, planner);

            this.ingressListener = new IngressEventListener(
                    fanoutCoordinator,
                    membership,
                    new DefaultMessagePolicyEngine(),
                    stateStore,
                    historyRepo,
                    true);
            ReflectionTestUtils.setField(this.ingressListener, "conversationService", conversationService);

            this.fanoutListener = new GroupFanoutEventListener(
                    mapper, membership, planner, producer, stateStore, 500);
        }
    }
}
