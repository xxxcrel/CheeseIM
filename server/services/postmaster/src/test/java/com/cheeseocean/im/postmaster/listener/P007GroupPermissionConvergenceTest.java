package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.GroupSendPermissionCode;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.event.GroupFanoutEvent;
import com.cheeseocean.im.common.api.group.GroupFanoutReceivePermissionResult;
import com.cheeseocean.im.common.api.group.GroupMemberPage;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionDecision;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionResult;
import com.cheeseocean.im.common.api.protocol.QueueMessageMapper;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.history.HistoryCommitInput;
import com.cheeseocean.im.common.core.history.HistoryCommitResult;
import com.cheeseocean.im.common.core.history.HistoryCommitStatus;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.cheeseocean.im.common.core.queue.BatchMessageProcessingException;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.send.MessageSendFingerprint;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.postmaster.delivery.OnlineDeliveryDispatcher;
import com.cheeseocean.im.postmaster.sender.MessageProducer;
import com.cheeseocean.im.postmaster.service.DefaultMessagePolicyEngine;
import com.cheeseocean.im.postmaster.service.GroupFanoutPlanner;
import com.cheeseocean.im.postmaster.service.GroupMembershipFacade;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P0-07 / C1 群权限收敛与版本隔离测试：验证群成员变更即时拒绝新发送、
 * 已提交重放不被后续禁言/退群拒绝且保留原成员版本、混批按版本拆分扩散任务以及扇出与当前成员授权求交集。
 *
 * @author xxxcrel
 */
class P007GroupPermissionConvergenceTest {

    @Test
    void kickedSenderInVersion11MustNotBeEndorsedByStaleVersion10CacheWhenBatchedWithVersion11Sender() {
        QueueAdapter queue = mock(QueueAdapter.class);
        GroupMembershipFacade groupFacade = mock(GroupMembershipFacade.class);
        MessageHistoryRepository historyRepo = stubSequentialRepo();
        ConversationStateStore state = mock(ConversationStateStore.class);

        // 第一次请求：版本 10，发送者 A 允许
        GroupMessageSendPermissionResult v10 = new GroupMessageSendPermissionResult();
        v10.setGroupId("crew");
        v10.setGroupType(GroupTypeEnum.NORMAL_GROUP);
        v10.setMembershipVersion(10L);
        v10.setDecisions(List.of(
                GroupMessageSendPermissionDecision.of("A", GroupSendPermissionCode.ALLOWED, 0L)));

        // 第二次请求：成员变更至版本 11，A 已被移出群（NOT_MEMBER），B 允许
        GroupMessageSendPermissionResult v11 = new GroupMessageSendPermissionResult();
        v11.setGroupId("crew");
        v11.setGroupType(GroupTypeEnum.NORMAL_GROUP);
        v11.setMembershipVersion(11L);
        v11.setDecisions(List.of(
                GroupMessageSendPermissionDecision.of("A", GroupSendPermissionCode.NOT_MEMBER, 0L),
                GroupMessageSendPermissionDecision.of("B", GroupSendPermissionCode.ALLOWED, 0L)));

        when(groupFacade.checkSendPermissions(eq("crew"), eq(List.of("A")))).thenReturn(v10);
        when(groupFacade.checkSendPermissions(eq("crew"), eq(List.of("A", "B")))).thenReturn(v11);
        when(groupFacade.checkSendPermissions(eq("crew"), eq(List.of("B")))).thenReturn(v11);

        IngressEventListener listener = new IngressEventListener(
                new IngressPostCommitFanoutCoordinator(
                        new MessageProducer(queue, new ObjectMapper(), mock(OnlineDeliveryDispatcher.class), 786432),
                        new GroupFanoutPlanner(200, 10, 524288)),
                groupFacade,
                new DefaultMessagePolicyEngine(),
                state,
                historyRepo,
                false);
        ReflectionTestUtils.setField(listener, "conversationService", mock(ConversationService.class));

        // 1. A 在版本 10 正常发言
        listener.onMessage(List.of(groupMsg("srv-1", "A", "crew")));

        // 2. 100ms 后 A 被踢出群（版本 11），同批到来 [A(被踢, 新消息), B(正常)]：必须立即按版本 11 拒绝下标 0 的 A
        BatchMessageProcessingException ex = assertThrows(
                BatchMessageProcessingException.class,
                () -> listener.onMessage(List.of(
                        groupMsg("srv-2", "A", "crew"),
                        groupMsg("srv-3", "B", "crew"))),
                "已被踢出的 A 发送的新消息绝不能被旧版本缓存允许并贴上版本 11");
        assertEquals(0, ex.getFailedIndex());
        assertTrue(ex.isNonRetryable());
    }

    @Test
    void mutedSenderMustBeRejectedImmediatelyWithoutWaitingForLocalCacheTtl() {
        QueueAdapter queue = mock(QueueAdapter.class);
        GroupMembershipFacade groupFacade = mock(GroupMembershipFacade.class);
        MessageHistoryRepository historyRepo = stubSequentialRepo();
        IngressEventListener listener = new IngressEventListener(
                new IngressPostCommitFanoutCoordinator(
                        new MessageProducer(queue, new ObjectMapper(), mock(OnlineDeliveryDispatcher.class), 786432),
                        new GroupFanoutPlanner(200, 10, 524288)),
                groupFacade,
                new DefaultMessagePolicyEngine(),
                mock(ConversationStateStore.class),
                historyRepo,
                false);
        ReflectionTestUtils.setField(listener, "conversationService", mock(ConversationService.class));

        GroupMessageSendPermissionResult allowedV1 = new GroupMessageSendPermissionResult();
        allowedV1.setGroupId("crew");
        allowedV1.setGroupType(GroupTypeEnum.SUPER_GROUP);
        allowedV1.setMembershipVersion(1L);
        allowedV1.setDecisions(List.of(
                GroupMessageSendPermissionDecision.of("A", GroupSendPermissionCode.ALLOWED, 0L)));

        GroupMessageSendPermissionResult mutedV2 = new GroupMessageSendPermissionResult();
        mutedV2.setGroupId("crew");
        mutedV2.setGroupType(GroupTypeEnum.SUPER_GROUP);
        mutedV2.setMembershipVersion(2L);
        mutedV2.setDecisions(List.of(
                GroupMessageSendPermissionDecision.of("A", GroupSendPermissionCode.MEMBER_MUTED,
                        System.currentTimeMillis() + 60_000L)));

        when(groupFacade.checkSendPermissions("crew", List.of("A"))).thenReturn(allowedV1, mutedV2);

        listener.onMessage(List.of(groupMsg("srv-a-1", "A", "crew")));

        BatchMessageProcessingException ex = assertThrows(
                BatchMessageProcessingException.class,
                () -> listener.onMessage(List.of(groupMsg("srv-a-2", "A", "crew"))),
                "禁言后紧接着的新消息必须立即拒绝，不得复用消费侧陈旧正授权缓存");
        assertEquals(0, ex.getFailedIndex());
        assertTrue(ex.isNonRetryable());
    }

    @Test
    void replayOfCommittedGroupMessageAfterSenderMutedOrRemovedMustRecoverOriginalSnapshotAndVersion()
            throws Exception {
        QueueAdapter queue = mock(QueueAdapter.class);
        List<GroupFanoutEvent> fanouts = new ArrayList<>();
        ObjectMapper mapper = new ObjectMapper();
        doAnswer(inv -> {
            if (TopicNames.GROUP_FANOUT.equals(inv.getArgument(0))) {
                fanouts.add(mapper.readValue((byte[]) inv.getArgument(2), GroupFanoutEvent.class));
            }
            return null;
        }).when(queue).send(anyString(), anyString(), any(byte[].class));

        GroupMembershipFacade groupFacade = mock(GroupMembershipFacade.class);
        GroupMessageSendPermissionResult deniedV11 = new GroupMessageSendPermissionResult();
        deniedV11.setGroupId("crew");
        deniedV11.setGroupType(GroupTypeEnum.NORMAL_GROUP);
        deniedV11.setMembershipVersion(11L);
        deniedV11.setDecisions(List.of(
                GroupMessageSendPermissionDecision.of("A", GroupSendPermissionCode.NOT_MEMBER, 0L)));
        when(groupFacade.checkSendPermissions("crew", List.of("A"))).thenReturn(deniedV11);

        Message committedV10 = groupMsg("srv-v10", "A", "crew");
        String fp = MessageSendFingerprint.resolvePayloadFingerprint(committedV10);
        MessageHistoryRepository.ClientMessageIdentity identity =
                new MessageHistoryRepository.ClientMessageIdentity("g:crew", "A", "cli-srv-v10");

        MessageIdMapping mapping = new MessageIdMapping();
        mapping.setConversationId("g:crew");
        mapping.setSenderId("A");
        mapping.setClientMsgId("cli-srv-v10");
        mapping.setServerMsgId("srv-v10");
        mapping.setSeq(5L);
        mapping.setSendTime(900_000L);
        mapping.setPayloadFingerprint(fp);

        MessageSlot slotV10 = new MessageSlot();
        slotV10.setSeq(5L);
        slotV10.setServerMsgId("srv-v10");
        slotV10.setClientMsgId("cli-srv-v10");
        slotV10.setSenderId("A");
        slotV10.setGroupId("crew");
        slotV10.setSessionType(ChatType.GROUP.getCode());
        slotV10.setContentType(ContentType.TEXT.getCode());
        slotV10.setContent("hi".getBytes(StandardCharsets.UTF_8));
        slotV10.setSendTime(900_000L);
        slotV10.setMembershipVersion(10L);

        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        when(historyRepo.findMappingsByClientIdentities(any()))
                .thenReturn(Map.of(identity, mapping));
        when(historyRepo.commitBatch(anyList())).thenAnswer(inv -> {
            List<HistoryCommitInput> inputs = inv.getArgument(0);
            HistoryCommitInput input = inputs.get(0);
            return List.of(new HistoryCommitResult(
                    input.originalIndex(),
                    "g:crew",
                    "A",
                    "cli-srv-v10",
                    "srv-v10",
                    5L,
                    900_000L,
                    10L,
                    fp,
                    HistoryCommitStatus.REPLAYED_EXISTING,
                    slotV10));
        });

        ConversationStateStore state = mock(ConversationStateStore.class);
        IngressEventListener listener = new IngressEventListener(
                new IngressPostCommitFanoutCoordinator(
                        new MessageProducer(queue, new ObjectMapper(), mock(OnlineDeliveryDispatcher.class), 786432),
                        new GroupFanoutPlanner(200, 10, 524288)),
                groupFacade,
                new DefaultMessagePolicyEngine(),
                state,
                historyRepo,
                false);
        ReflectionTestUtils.setField(listener, "conversationService", mock(ConversationService.class));

        Message replay = groupMsg("srv-v10", "A", "crew");
        listener.onMessage(List.of(replay));

        assertEquals(5L, replay.getSeq());
        assertEquals(10L, replay.getMembershipVersion(),
                "已提交重放必须保留原成员版本 10，禁止被当前版本 11 覆写");
        assertEquals(1, fanouts.size());
        assertEquals(10L, fanouts.get(0).getMembershipVersion());
        verify(state).advanceConversationPublished("g:crew", 5L, 10L);
        verify(historyRepo).commitBatch(argThat(inputs -> inputs.size() == 1 && inputs.get(0).replayOnly()));
    }

    @Test
    void mixedBatchWithReplayedV10AndNewV11MustSplitFanoutJobsAndPairMaxSeqWithV11() throws Exception {
        QueueAdapter queue = mock(QueueAdapter.class);
        List<GroupFanoutEvent> fanouts = new ArrayList<>();
        ObjectMapper mapper = new ObjectMapper();
        doAnswer(inv -> {
            List<KeyedMessage<byte[]>> batch = inv.getArgument(1);
            for (KeyedMessage<byte[]> item : batch) {
                fanouts.add(mapper.readValue(item.payload(), GroupFanoutEvent.class));
            }
            return null;
        }).when(queue).sendBatch(eq(TopicNames.GROUP_FANOUT), anyList());

        GroupMembershipFacade groupFacade = mock(GroupMembershipFacade.class);
        GroupMessageSendPermissionResult allowedV11 = new GroupMessageSendPermissionResult();
        allowedV11.setGroupId("crew");
        allowedV11.setGroupType(GroupTypeEnum.NORMAL_GROUP);
        allowedV11.setMembershipVersion(11L);
        allowedV11.setDecisions(List.of(
                GroupMessageSendPermissionDecision.of("A", GroupSendPermissionCode.ALLOWED, 0L),
                GroupMessageSendPermissionDecision.of("B", GroupSendPermissionCode.ALLOWED, 0L)));
        when(groupFacade.checkSendPermissions("crew", List.of("A", "B"))).thenReturn(allowedV11);

        MessageSlot slotV10 = new MessageSlot();
        slotV10.setSeq(5L);
        slotV10.setServerMsgId("srv-replayed-v10");
        slotV10.setClientMsgId("cli-srv-replayed-v10");
        slotV10.setSenderId("A");
        slotV10.setGroupId("crew");
        slotV10.setSessionType(ChatType.GROUP.getCode());
        slotV10.setContentType(ContentType.TEXT.getCode());
        slotV10.setContent("hi".getBytes(StandardCharsets.UTF_8));
        slotV10.setSendTime(900_000L);
        slotV10.setMembershipVersion(10L);

        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        when(historyRepo.commitBatch(anyList())).thenAnswer(inv -> {
            List<HistoryCommitInput> inputs = inv.getArgument(0);
            List<HistoryCommitResult> results = new ArrayList<>(inputs.size());
            for (HistoryCommitInput input : inputs) {
                if ("srv-replayed-v10".equals(input.message().getServerMsgId())) {
                    results.add(new HistoryCommitResult(
                            input.originalIndex(), "g:crew", "A", "cli-srv-replayed-v10",
                            "srv-replayed-v10", 5L, 900_000L, 10L, input.payloadFingerprint(),
                            HistoryCommitStatus.REPLAYED_EXISTING, slotV10));
                } else {
                    results.add(new HistoryCommitResult(
                            input.originalIndex(), "g:crew", "B", "cli-srv-new-v11",
                            "srv-new-v11", 6L, 1_000_000L, input.candidateMembershipVersion(),
                            input.payloadFingerprint(), HistoryCommitStatus.NEWLY_COMMITTED, null));
                }
            }
            return results;
        });

        ConversationStateStore state = mock(ConversationStateStore.class);
        IngressEventListener listener = new IngressEventListener(
                new IngressPostCommitFanoutCoordinator(
                        new MessageProducer(queue, new ObjectMapper(), mock(OnlineDeliveryDispatcher.class), 786432),
                        new GroupFanoutPlanner(200, 10, 524288)),
                groupFacade,
                new DefaultMessagePolicyEngine(),
                state,
                historyRepo,
                true);
        ReflectionTestUtils.setField(listener, "conversationService", mock(ConversationService.class));

        Message replayedV10 = groupMsg("srv-replayed-v10", "A", "crew");
        Message newV11 = groupMsg("srv-new-v11", "B", "crew");
        listener.onMessage(List.of(replayedV10, newV11));

        assertEquals(5L, replayedV10.getSeq());
        assertEquals(10L, replayedV10.getMembershipVersion());
        assertEquals(6L, newV11.getSeq());
        assertEquals(11L, newV11.getMembershipVersion());

        // V10 与 V11 必须拆分成两个独立 GroupFanoutEvent，且会话发布水位成对推进至 (6, 11)
        assertEquals(2, fanouts.size());
        assertEquals(List.of(10L, 11L), fanouts.stream().map(GroupFanoutEvent::getMembershipVersion).toList());
        assertEquals(List.of(5L), fanouts.get(0).getMessages().stream().map(Message::getSeq).toList());
        assertEquals(List.of(6L), fanouts.get(1).getMessages().stream().map(Message::getSeq).toList());
        verify(state).advanceConversationPublished("g:crew", 6L, 11L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void groupFanoutListenerMustIntersectOriginalMembershipVersionWithCurrentAuthorization() throws Exception {
        QueueAdapter queue = mock(QueueAdapter.class);
        OnlineDeliveryDispatcher deliveryDispatcher = mock(OnlineDeliveryDispatcher.class);
        List<KeyedMessage<Message>> deliveries = new ArrayList<>();
        doAnswer(inv -> {
            List<Message> templates = inv.getArgument(0);
            List<String> memberIds = inv.getArgument(1);
            for (Message template : templates) {
                for (String memberId : memberIds) {
                    Message copy = new Message();
                    copy.setServerMsgId(template.getServerMsgId());
                    copy.setClientMsgId(template.getClientMsgId());
                    copy.setSenderId(template.getSenderId());
                    copy.setGroupId(template.getGroupId());
                    copy.setConversationId(template.getConversationId());
                    copy.setChatType(template.getChatType());
                    copy.setContentType(template.getContentType());
                    copy.setContent(template.getContent());
                    copy.setSeq(template.getSeq());
                    copy.setMembershipVersion(template.getMembershipVersion());
                    copy.setReceiverId(memberId);
                    deliveries.add(new KeyedMessage<>(copy.getConversationId() + ":" + memberId, copy));
                }
            }
            return null;
        }).when(deliveryDispatcher).deliverGroupBatch(anyList(), anyList());

        GroupMembershipFacade membership = mock(GroupMembershipFacade.class);
        // V10 快照包含 A, B, C（不包含 V11 后入群的 D）
        GroupMemberPage v10Page = new GroupMemberPage();
        v10Page.setUserIds(List.of("A", "B", "C"));
        v10Page.setHasMore(false);
        when(membership.loadGroupMembersPage(eq("crew"), eq(10L), anyLong(), anyString(), anyString(), anyInt()))
                .thenReturn(v10Page);

        GroupFanoutReceivePermissionResult v11Auth =
                new GroupFanoutReceivePermissionResult(11L, List.of("A", "B"));
        when(membership.checkFanoutReceivePermissions("crew", 10L, List.of("A", "B", "C"))).thenReturn(v11Auth);

        ConversationStateStore state = mock(ConversationStateStore.class);
        GroupFanoutEventListener worker = new GroupFanoutEventListener(
                new ObjectMapper(), membership, new GroupFanoutPlanner(200, 10, 524288),
                new MessageProducer(queue, new ObjectMapper(), deliveryDispatcher, 786432), state, 200);

        Message msg = groupMsg("srv-v10", "A", "crew");
        msg.setSeq(5L);
        msg.setMembershipVersion(10L);
        GroupFanoutEvent event = new GroupFanoutEvent();
        event.setJobId("job-v10");
        event.setGroupId("crew");
        event.setConversationId("g:crew");
        event.setMembershipVersion(10L);
        event.setMessages(List.of(msg));

        worker.handle(event);

        // C 已退群不再投递；D 不在 V10 快照中不扩投；仅 A 与 B（含禁言在群成员）收到投递。
        assertEquals(List.of("A", "B"),
                deliveries.stream().map(d -> d.payload().getReceiverId()).toList());
        verify(membership).checkFanoutReceivePermissions("crew", 10L, List.of("A", "B", "C"));
        verify(membership, never()).checkSendPermissions(anyString(), anyList());
    }

    @Test
    @SuppressWarnings("unchecked")
    void groupFanoutListenerPassesEventMembershipVersionToReceiveFastPath() throws Exception {
        QueueAdapter queue = mock(QueueAdapter.class);
        OnlineDeliveryDispatcher deliveryDispatcher = mock(OnlineDeliveryDispatcher.class);
        List<KeyedMessage<Message>> deliveries = new ArrayList<>();
        doAnswer(inv -> {
            List<Message> templates = inv.getArgument(0);
            List<String> memberIds = inv.getArgument(1);
            for (Message template : templates) {
                for (String memberId : memberIds) {
                    Message copy = new Message();
                    copy.setServerMsgId(template.getServerMsgId());
                    copy.setClientMsgId(template.getClientMsgId());
                    copy.setSenderId(template.getSenderId());
                    copy.setGroupId(template.getGroupId());
                    copy.setConversationId(template.getConversationId());
                    copy.setChatType(template.getChatType());
                    copy.setContentType(template.getContentType());
                    copy.setContent(template.getContent());
                    copy.setSeq(template.getSeq());
                    copy.setMembershipVersion(template.getMembershipVersion());
                    copy.setReceiverId(memberId);
                    deliveries.add(new KeyedMessage<>(copy.getConversationId() + ":" + memberId, copy));
                }
            }
            return null;
        }).when(deliveryDispatcher).deliverGroupBatch(anyList(), anyList());

        GroupMembershipFacade membership = mock(GroupMembershipFacade.class);
        GroupMemberPage v12Page = new GroupMemberPage();
        v12Page.setUserIds(List.of("A", "B"));
        v12Page.setHasMore(false);
        when(membership.loadGroupMembersPage(eq("crew"), eq(12L), anyLong(), anyString(), anyString(), anyInt()))
                .thenReturn(v12Page);

        GroupFanoutReceivePermissionResult fastAllowed =
                new GroupFanoutReceivePermissionResult(12L, List.of("A", "B"));
        when(membership.checkFanoutReceivePermissions("crew", 12L, List.of("A", "B"))).thenReturn(fastAllowed);

        GroupFanoutEventListener worker = new GroupFanoutEventListener(
                new ObjectMapper(), membership, new GroupFanoutPlanner(200, 10, 524288),
                new MessageProducer(queue, new ObjectMapper(), deliveryDispatcher, 786432),
                mock(ConversationStateStore.class),
                200);

        Message msg = groupMsg("srv-v12", "A", "crew");
        msg.setSeq(9L);
        msg.setMembershipVersion(12L);
        GroupFanoutEvent event = new GroupFanoutEvent();
        event.setJobId("job-v12");
        event.setGroupId("crew");
        event.setConversationId("g:crew");
        event.setMembershipVersion(12L);
        event.setMessages(List.of(msg));

        worker.handle(event);

        verify(membership).checkFanoutReceivePermissions("crew", 12L, List.of("A", "B"));
        verify(membership, never()).checkSendPermissions(anyString(), anyList());
        assertEquals(List.of("A", "B"),
                deliveries.stream().map(d -> d.payload().getReceiverId()).toList());
    }

    private static MessageHistoryRepository stubSequentialRepo() {
        MessageHistoryRepository repo = mock(MessageHistoryRepository.class);
        Map<String, AtomicLong> counters = new LinkedHashMap<>();
        when(repo.commitBatch(anyList())).thenAnswer(inv -> {
            List<HistoryCommitInput> inputs = inv.getArgument(0);
            List<HistoryCommitResult> results = new ArrayList<>(inputs.size());
            for (HistoryCommitInput input : inputs) {
                long seq = counters.computeIfAbsent(input.conversationId(), ignored -> new AtomicLong(0L))
                        .incrementAndGet();
                Message msg = input.message();
                long sendTime = msg.getSendTime() == null ? 0L : msg.getSendTime();
                results.add(new HistoryCommitResult(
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
                        null));
            }
            return results;
        });
        return repo;
    }

    private static Message groupMsg(String serverMsgId, String senderId, String groupId) {
        Message msg = new Message();
        msg.setServerMsgId(serverMsgId);
        msg.setClientMsgId("cli-" + serverMsgId);
        msg.setSenderId(senderId);
        msg.setGroupId(groupId);
        msg.setChatType(ChatType.GROUP);
        msg.setContentType(ContentType.TEXT);
        msg.setContent("hi".getBytes(StandardCharsets.UTF_8));
        msg.setSendTime(System.currentTimeMillis());
        MessageOptions options = new MessageOptions();
        options.setNeedHistory(true);
        options.setNeedOnlinePush(true);
        options.setNeedUnreadCount(true);
        msg.setOptions(options);
        return msg;
    }
}
