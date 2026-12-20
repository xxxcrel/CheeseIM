package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dto.conversation.ConversationIncrementalSyncResult;
import com.cheeseocean.im.common.api.dto.conversation.EnsureSingleConversationRequest;
import com.cheeseocean.im.common.api.dto.conversation.SetConversationRequest;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.GroupSendPermissionCode;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.event.GroupFanoutEvent;
import com.cheeseocean.im.common.api.group.GroupMemberPage;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionDecision;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionResult;
import com.cheeseocean.im.common.api.protocol.ProtoMessageMapper;
import com.cheeseocean.im.common.api.protocol.proto.ProtoMessage;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.store.fanout.GroupFanoutJobStore;
import com.cheeseocean.im.common.core.store.idempotency.ingress.IngressMessageInboxStore;
import com.cheeseocean.im.common.core.store.sequence.SequenceRange;
import com.cheeseocean.im.postmaster.sender.HistoryEventProducer;
import com.cheeseocean.im.postmaster.sender.MessageProducer;
import com.cheeseocean.im.postmaster.service.ConversationSeqService;
import com.cheeseocean.im.postmaster.service.DefaultMessagePolicyEngine;
import com.cheeseocean.im.postmaster.service.GroupFanoutPlanner;
import com.cheeseocean.im.postmaster.service.GroupMembershipFacade;
import com.cheeseocean.im.postmaster.service.UserMaxSeqPersistenceWriter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P0-02 首次上线独立验收探针：验证普通群成员增量变更后无版本 conv:view_ready 饿死新成员问题。
 *
 * @author xxxcrel
 */
class P002GroupAndDeleteIndependentAuditTest {

    @Test
    void probeD1NormalGroupNewMemberMustNotBeStarvedWhenInviteCreateRpcFailsAndViewReadyIsR() {
        QueueAdapter queue = mock(QueueAdapter.class);
        GroupMembershipFacade membership = mock(GroupMembershipFacade.class);
        ConversationSeqService seqService = mock(ConversationSeqService.class);
        UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        MessageHistoryRepository historyRepository = mock(MessageHistoryRepository.class);
        GroupFanoutJobStore fanoutJobStore = mock(GroupFanoutJobStore.class);
        ObjectMapper mapper = new ObjectMapper();

        AtomicLong seqCounter = new AtomicLong(0L);
        AtomicLong membershipVersion = new AtomicLong(1L);
        AtomicReference<List<String>> currentMembers = new AtomicReference<>(List.of("u1", "u2"));
        List<GroupFanoutEvent> emittedFanouts = new ArrayList<>();
        List<KeyedMessage<Message>> deliveries = new ArrayList<>();
        Map<String, String> viewReadyTokens = new ConcurrentHashMap<>();
        Map<String, UserConversation> views = new ConcurrentHashMap<>();

        ConversationStateStore stateStore = new ConversationStateStore() {
            @Override
            public void setConversationMaxSeq(String conversationId, long seq) {
            }

            @Override
            public Long getConversationMaxSeq(String conversationId) {
                return null;
            }

            @Override
            public void setUserMaxSeq(String userId, String conversationId, long seq) {
            }

            @Override
            public void advanceUserMaxSeq(String userId, String conversationId, long maxSeq, int unreadDelta) {
            }

            @Override
            public Long getUserMaxSeq(String userId, String conversationId) {
                return null;
            }

            @Override
            public void setUserReadSeq(String userId, String conversationId, long readSeq) {
            }

            @Override
            public Long getUserReadSeq(String userId, String conversationId) {
                return null;
            }

            @Override
            public ReadState advanceReadState(
                    String userId, String conversationId, long requestedReadSeq,
                    long knownReadSeq, long knownMaxSeq) {
                return new ReadState(requestedReadSeq, 0, false);
            }

            @Override
            public ReadState advanceReadState(
                    String userId, String conversationId, long requestedReadSeq,
                    long knownReadSeq, long knownMaxSeq, Integer exactUnread) {
                return new ReadState(requestedReadSeq, 0, false);
            }

            @Override
            public int getUnread(String userId, String conversationId) {
                return 0;
            }

            @Override
            public void incrementUnread(String userId, String conversationId) {
            }

            @Override
            public void invalidateUnread(String userId, String conversationId) {
            }

            @Override
            public void setUnread(String userId, String conversationId, int unreadCount) {
            }

            @Override
            public String getConversationViewReadyToken(String conversationId) {
                return viewReadyTokens.get(conversationId);
            }

            @Override
            public Map<String, String> getConversationViewReadyTokens(Collection<String> conversationIds) {
                Map<String, String> out = new LinkedHashMap<>();
                for (String id : conversationIds) {
                    String token = viewReadyTokens.get(id);
                    if (token != null) {
                        out.put(id, token);
                    }
                }
                return out;
            }

            @Override
            public String claimConversationViewProbeTokenIfAbsent(String conversationId) {
                return viewReadyTokens.computeIfAbsent(conversationId, ignored -> VIEW_PENDING_PROBE_PREFIX + UUID.randomUUID());
            }

            @Override
            public boolean markConversationViewReadyIfUnchanged(
                    String conversationId,
                    String expectedToken,
                    String readyValue) {
                String current = viewReadyTokens.get(conversationId);
                if (readyValue.equals(current)) {
                    return true;
                }
                if (current != null && current.startsWith(VIEW_DELETE_PENDING_PREFIX)) {
                    return false;
                }
                if (expectedToken == null) {
                    return viewReadyTokens.putIfAbsent(conversationId, readyValue) == null;
                }
                return viewReadyTokens.replace(conversationId, expectedToken, readyValue);
            }

            @Override
            public void invalidateConversationViewReady(String conversationId) {
                viewReadyTokens.put(conversationId, "D:" + UUID.randomUUID());
            }
        };

        ConversationService conversationService = mock(ConversationService.class);
        when(conversationService.ensureGroupChatConversations(anyString(), anyString(), anyList(), anyLong()))
                .thenAnswer(inv -> {
                    String groupId = inv.getArgument(0);
                    String convId = inv.getArgument(1);
                    List<String> members = inv.getArgument(2);
                    for (String m : members) {
                        UserConversation uc = new UserConversation();
                        uc.setOwnerUserId(m);
                        uc.setConversationId(convId);
                        uc.setChatType(ChatType.GROUP.getCode());
                        uc.setTargetId(groupId);
                        views.putIfAbsent(m + "\0" + convId, uc);
                    }
                    return true;
                });

        IngressMessageInboxStore inbox = new IngressMessageInboxStore() {
            private final Map<String, Long> seqs = new ConcurrentHashMap<>();

            @Override
            public List<Claim> claimBatch(List<ClaimRequest> requests, String ownerToken, long nowMillis) {
                return requests.stream()
                        .map(r -> new Claim(r.key(), ClaimStatus.ACQUIRED, seqs.getOrDefault(r.key(), 0L), nowMillis + 30_000L))
                        .toList();
            }

            @Override
            public Map<String, Long> bindSequences(List<SequenceBinding> bindings, String ownerToken) {
                Map<String, Long> out = new LinkedHashMap<>();
                for (SequenceBinding b : bindings) {
                    seqs.putIfAbsent(b.key(), b.proposedSeq());
                    out.put(b.key(), seqs.get(b.key()));
                }
                return out;
            }

            @Override
            public void completeBatch(List<String> keys, String ownerToken) {
            }

            @Override
            public void releaseBatch(List<String> keys, String ownerToken) {
            }
        };

        when(seqService.allocateBatch(anyString(), anyInt())).thenAnswer(inv -> {
            int count = inv.getArgument(1);
            long start = seqCounter.getAndAdd(count) + 1L;
            return new ConversationSeqService.SeqBatch(new SequenceRange(start, start + count - 1L));
        });
        when(historyRepository.findMappingsByServerMessageIds(anyList())).thenReturn(Map.of());
        when(membership.checkSendPermissions(anyString(), anyList())).thenAnswer(inv -> {
            String groupId = inv.getArgument(0);
            List<String> senders = inv.getArgument(1);
            GroupMessageSendPermissionResult result = new GroupMessageSendPermissionResult();
            result.setGroupId(groupId);
            result.setGroupType(GroupTypeEnum.NORMAL_GROUP);
            result.setMembershipVersion(membershipVersion.get());
            result.setDecisions(senders.stream()
                    .map(s -> GroupMessageSendPermissionDecision.of(s, GroupSendPermissionCode.ALLOWED, 0L))
                    .toList());
            return result;
        });
        when(membership.loadGroupMembersPage(anyString(), anyLong(), anyLong(), anyString(), anyString(), anyInt()))
                .thenAnswer(inv -> {
                    GroupMemberPage page = new GroupMemberPage();
                    page.setUserIds(currentMembers.get());
                    page.setHasMore(false);
                    return page;
                });
        doAnswer(inv -> {
            String topic = inv.getArgument(0);
            byte[] payload = inv.getArgument(2);
            if (TopicNames.GROUP_FANOUT.equals(topic)) {
                emittedFanouts.add(mapper.readValue(payload, GroupFanoutEvent.class));
            }
            return null;
        }).when(queue).send(anyString(), anyString(), any(byte[].class));
        doAnswer(inv -> {
            List<KeyedMessage<byte[]>> batch = inv.getArgument(1);
            for (KeyedMessage<byte[]> item : batch) {
                deliveries.add(new KeyedMessage<>(
                        item.key(),
                        ProtoMessageMapper.fromProto(ProtoMessage.parseFrom(item.payload()))));
            }
            return null;
        }).when(queue).sendBatch(eq(TopicNames.DELIVERY), anyList());

        IngressEventListener ingress = new IngressEventListener(
                new MessageProducer(queue),
                new HistoryEventProducer(queue),
                membership,
                seqService,
                new DefaultMessagePolicyEngine(),
                new GroupFanoutPlanner(200, 50, 524288),
                stateStore,
                writer,
                inbox,
                historyRepository,
                true,
                300_000L);
        ReflectionTestUtils.setField(ingress, "conversationService", conversationService);

        GroupFanoutEventListener fanoutWorker = new GroupFanoutEventListener(
                mapper,
                membership,
                new GroupFanoutPlanner(200, 50, 524288),
                new MessageProducer(queue),
                stateStore,
                writer,
                fanoutJobStore,
                500,
                60);
        ReflectionTestUtils.setField(fanoutWorker, "conversationService", conversationService);

        // 1. membershipVersion=1（成员 u1, u2）发送首条群消息，完成建会话并标记 conv:view_ready=R:1。
        ingress.onMessage(List.of(groupMessage("srv-g1", "u1", "crew")));
        assertEquals(1, emittedFanouts.size());
        fanoutWorker.handle(emittedFanouts.get(0));
        assertNotNull(views.get("u1\0g:crew"));
        assertNotNull(views.get("u2\0g:crew"));
        assertEquals(ConversationStateStore.groupViewReadyValue(1L), viewReadyTokens.get("g:crew"));

        // 2. u3 入群（membershipVersion 升至 2），模拟极端故障下 u3 仍缺失视图且缓存残留旧版本 R:1（或旧无版本 R）。
        membershipVersion.set(2L);
        currentMembers.set(List.of("u1", "u2", "u3"));
        deliveries.clear();

        // 3. u2 发送新群消息（避开 u1 的 5s 本地权限缓存，直接拿到 membershipVersion=2），
        //    投递到达 u3 时必须能为新成员 u3 补建群会话视图并将就绪标记升级为 R:2。
        ingress.onMessage(List.of(groupMessage("srv-g2", "u2", "crew")));
        assertEquals(2, emittedFanouts.size());
        GroupFanoutEvent secondFanout = emittedFanouts.get(1);
        assertEquals(2L, secondFanout.getMembershipVersion());
        fanoutWorker.handle(secondFanout);

        boolean u3Delivered = deliveries.stream().anyMatch(item -> "u3".equals(item.payload().getReceiverId()));
        assertTrue(u3Delivered, "u3 已收到 membershipVersion=2 的群消息投递");
        assertNotNull(views.get("u3\0g:crew"),
                "membershipVersion 变更后旧版本就绪标记不得导致新成员 u3 收到消息却长期缺失群会话视图");
        assertEquals(ConversationStateStore.groupViewReadyValue(2L), viewReadyTokens.get("g:crew"));
    }

    private static Message groupMessage(String serverMsgId, String senderId, String groupId) {
        Message msg = new Message();
        msg.setServerMsgId(serverMsgId);
        msg.setClientMsgId("cli-" + serverMsgId);
        msg.setSenderId(senderId);
        msg.setGroupId(groupId);
        msg.setChatType(ChatType.GROUP);
        msg.setContentType(ContentType.TEXT);
        msg.setContent("hello".getBytes());
        msg.setSendTime(1_735_000_000_000L);
        return msg;
    }
}
