package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchPayload;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.ControlEventTypeEnum;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.GroupSendPermissionCode;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.event.GroupFanoutEvent;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionDecision;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionResult;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.history.HistoryCommitInput;
import com.cheeseocean.im.common.core.history.HistoryCommitResult;
import com.cheeseocean.im.common.core.history.HistoryCommitStatus;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.cheeseocean.im.common.core.queue.BatchMessageProcessingException;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.send.MessageSendFingerprint;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.store.idempotency.ingress.IngressMessageInboxStore;
import com.cheeseocean.im.postmaster.sender.MessageProducer;
import com.cheeseocean.im.postmaster.service.DefaultMessagePolicyEngine;
import com.cheeseocean.im.postmaster.service.GroupFanoutPlanner;
import com.cheeseocean.im.postmaster.service.GroupMembershipFacade;
import com.cheeseocean.im.postmaster.service.UserMaxSeqPersistenceWriter;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P0-2 群消息入站后权限拒绝收敛测试。
 *
 * <p>验证网关放行（已回 ACK）后在消费侧被权威权限拒绝且无持久历史映射的消息，
 * 能够持久化 {@link ControlEventTypeEnum#MESSAGE_SEND_REJECTED}、尽力推送在线通知、
 * 保护前序正常提交、不提前拒绝后序条目，且绝不误拒已提交重放。</p>
 *
 * @author xxxcrel
 */
class IngressSendRejectionConvergenceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void postAckDeniedGroupSendWithoutMappingShouldPersistControlEventPushOnlineWriteNoHistoryAndThrowNonRetryable()
            throws Exception {
        QueueAdapter queue = mock(QueueAdapter.class);
        GroupMembershipFacade groupFacade = mock(GroupMembershipFacade.class);
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        when(historyRepo.findMappingsByClientIdentities(any())).thenReturn(Map.of());

        GroupMessageSendPermissionResult denied = permissionResult("crew", 12L, List.of(
                GroupMessageSendPermissionDecision.of("u-kicked", GroupSendPermissionCode.NOT_MEMBER, 0L)));
        when(groupFacade.checkSendPermissions("crew", List.of("u-kicked"))).thenReturn(denied);

        ConversationControlEventRepository controlEventRepo = mock(ConversationControlEventRepository.class);
        when(controlEventRepo.appendPartitioned(any())).thenAnswer(inv -> {
            ConversationControlEvent arg = inv.getArgument(0);
            ConversationControlEvent saved = new ConversationControlEvent();
            saved.setEventId(arg.getEventId());
            saved.setConversationId(arg.getConversationId());
            saved.setType(arg.getType());
            saved.setTargetUserIds(arg.getTargetUserIds());
            saved.setPayload(arg.getPayload());
            saved.setExpiresAt(arg.getExpiresAt());
            return List.of(saved);
        });
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        when(dispatcher.dispatch(any())).thenReturn(true);

        IngressSendRejectionNotifier notifier =
                new IngressSendRejectionNotifier(controlEventRepo, objectMapper, dispatcher);
        IngressEventListener listener = createListener(queue, groupFacade, historyRepo, notifier);

        Message msg = groupMsg("srv-denied-1", "cli-denied-1", "u-kicked", "crew");
        long beforeMs = System.currentTimeMillis();
        BatchMessageProcessingException ex = assertThrows(
                BatchMessageProcessingException.class,
                () -> listener.onMessage(List.of(msg)));
        long afterMs = System.currentTimeMillis();

        assertEquals(0, ex.getFailedIndex());
        assertTrue(ex.isNonRetryable());
        verify(historyRepo, never()).commitBatch(anyList());
        verify(queue, never()).send(anyString(), anyString(), any(byte[].class));
        verify(queue, never()).sendBatch(anyString(), anyList());

        ArgumentCaptor<ConversationControlEvent> eventCaptor = ArgumentCaptor.forClass(ConversationControlEvent.class);
        verify(controlEventRepo, times(1)).appendPartitioned(eventCaptor.capture());
        ConversationControlEvent persisted = eventCaptor.getValue();
        assertEquals("send-rejected:srv-denied-1", persisted.getEventId());
        assertEquals("g:crew", persisted.getConversationId());
        assertEquals(ControlEventTypeEnum.MESSAGE_SEND_REJECTED, persisted.getType());
        assertEquals(List.of("u-kicked"), persisted.getTargetUserIds());
        long sevenDaysMs = 7L * 24 * 60 * 60 * 1000;
        assertTrue(persisted.getExpiresAt() >= beforeMs + sevenDaysMs
                && persisted.getExpiresAt() <= afterMs + sevenDaysMs + 1000L);

        Map<String, Object> payload = objectMapper.readValue(
                persisted.getPayload(), new TypeReference<>() { });
        assertEquals("g:crew", payload.get("conversationId"));
        assertEquals("srv-denied-1", payload.get("serverMsgId"));
        assertEquals("cli-denied-1", payload.get("clientMsgId"));
        assertEquals("u-kicked", payload.get("senderId"));
        assertEquals(ErrorCode.GROUP_NOT_MEMBER.getCode(), ((Number) payload.get("code")).intValue());
        assertEquals("NOT_MEMBER", payload.get("permission"));
        assertNotNull(payload.get("reason"));
        assertFalse(payload.get("reason").toString().isBlank());
        long rejectedAt = ((Number) payload.get("rejectedAt")).longValue();
        assertTrue(rejectedAt >= beforeMs && rejectedAt <= afterMs);

        ArgumentCaptor<ControlNotificationReq> reqCaptor = ArgumentCaptor.forClass(ControlNotificationReq.class);
        verify(dispatcher, times(1)).dispatch(reqCaptor.capture());
        ControlNotificationReq req = reqCaptor.getValue();
        assertEquals("u-kicked", req.getUserId());
        assertEquals("send-rejected:srv-denied-1", req.getDeliveryId());
        assertEquals(CommandType.CHAT_RECV, req.getEnvelope().getCommand());
        assertEquals("send-rejected:srv-denied-1", req.getEnvelope().getRequestId());

        DispatchPayload dispatchPayload = assertInstanceOf(DispatchPayload.class, req.getEnvelope().getBody());
        Message pushed = dispatchPayload.getMsg();
        assertEquals("send-rejected:srv-denied-1", pushed.getServerMsgId());
        assertEquals("cli-denied-1", pushed.getClientMsgId());
        assertEquals("u-kicked", pushed.getSenderId());
        assertEquals(ChatType.GROUP, pushed.getChatType());
        assertEquals("crew", pushed.getGroupId());
        assertEquals(ContentType.MESSAGE_SEND_REJECTED, pushed.getContentType());
        assertEquals(persisted.getPayload(), new String(pushed.getContent(), StandardCharsets.UTF_8));
        assertEquals(rejectedAt, pushed.getSendTime());
        assertEquals(rejectedAt, pushed.getCreateTime());
        assertFalse(pushed.getOptions().getNeedHistory());
        assertFalse(pushed.getOptions().getNeedUnreadCount());
        assertTrue(pushed.getOptions().getNeedOnlinePush());
        assertFalse(pushed.getOptions().getNeedOfflinePush());
        assertTrue(pushed.getOptions().getNotification());

        verify(controlEventRepo).markDeliveredDirectly("send-rejected:srv-denied-1");
    }

    @Test
    void onlinePushFailureShouldBeSwallowedWhileStorageFailureShouldPropagateForRetry() {
        QueueAdapter queue = mock(QueueAdapter.class);
        GroupMembershipFacade groupFacade = mock(GroupMembershipFacade.class);
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        when(historyRepo.findMappingsByClientIdentities(any())).thenReturn(Map.of());

        GroupMessageSendPermissionResult muted = permissionResult("crew", 13L, List.of(
                GroupMessageSendPermissionDecision.of("u-muted", GroupSendPermissionCode.MEMBER_MUTED, 999999L)));
        when(groupFacade.checkSendPermissions("crew", List.of("u-muted"))).thenReturn(muted);

        // 1. 在线直推异常被捕获，仍抛出不可重试的 BatchMessageProcessingException
        ConversationControlEventRepository okRepo = mock(ConversationControlEventRepository.class);
        when(okRepo.appendPartitioned(any())).thenAnswer(
                inv -> List.of(inv.<ConversationControlEvent>getArgument(0)));
        ControlNotificationDispatcher failingDispatcher = mock(ControlNotificationDispatcher.class);
        when(failingDispatcher.dispatch(any())).thenThrow(new RuntimeException("gateway rpc timeout"));

        IngressEventListener onlineFailListener = createListener(
                queue, groupFacade, historyRepo,
                new IngressSendRejectionNotifier(okRepo, objectMapper, failingDispatcher));
        BatchMessageProcessingException nonRetryable = assertThrows(
                BatchMessageProcessingException.class,
                () -> onlineFailListener.onMessage(List.of(
                        groupMsg("srv-muted-1", "cli-muted-1", "u-muted", "crew"))));
        assertEquals(0, nonRetryable.getFailedIndex());
        assertTrue(nonRetryable.isNonRetryable());
        verify(okRepo, times(1)).appendPartitioned(any());
        verify(okRepo, never()).markDeliveredDirectly(anyString());

        // 2. 控制事件持久化异常必须向上抛出（不可吞并成 DLT 跳过），驱动队列重试
        ConversationControlEventRepository failingRepo = mock(ConversationControlEventRepository.class);
        when(failingRepo.appendPartitioned(any())).thenThrow(new IllegalStateException("postgres unavailable"));
        ControlNotificationDispatcher okDispatcher = mock(ControlNotificationDispatcher.class);

        IngressEventListener storageFailListener = createListener(
                queue, groupFacade, historyRepo,
                new IngressSendRejectionNotifier(failingRepo, objectMapper, okDispatcher));
        IllegalStateException retryable = assertThrows(
                IllegalStateException.class,
                () -> storageFailListener.onMessage(List.of(
                        groupMsg("srv-muted-2", "cli-muted-2", "u-muted", "crew"))));
        assertEquals("postgres unavailable", retryable.getMessage());
        verify(okDispatcher, never()).dispatch(any());
    }

    @Test
    void validPrefixShouldCommitAndFanoutWhileSuffixRejectedEntryMustNotEmitPrematureRejection() throws Exception {
        QueueAdapter queue = mock(QueueAdapter.class);
        List<GroupFanoutEvent> fanouts = new ArrayList<>();
        doAnswer(inv -> {
            if (TopicNames.GROUP_FANOUT.equals(inv.getArgument(0))) {
                fanouts.add(objectMapper.readValue((byte[]) inv.getArgument(2), GroupFanoutEvent.class));
            }
            return null;
        }).when(queue).send(anyString(), anyString(), any(byte[].class));

        GroupMembershipFacade groupFacade = mock(GroupMembershipFacade.class);
        GroupMessageSendPermissionResult mixed = permissionResult("crew", 15L, List.of(
                GroupMessageSendPermissionDecision.of("u-ok", GroupSendPermissionCode.ALLOWED, 0L),
                GroupMessageSendPermissionDecision.of("u-denied-1", GroupSendPermissionCode.NOT_MEMBER, 0L),
                GroupMessageSendPermissionDecision.of("u-denied-2", GroupSendPermissionCode.MEMBER_MUTED, 999999L)));
        when(groupFacade.checkSendPermissions("crew", List.of("u-ok", "u-denied-1", "u-denied-2")))
                .thenReturn(mixed);

        MessageHistoryRepository historyRepo = stubSequentialRepo();
        ConversationControlEventRepository controlEventRepo = mock(ConversationControlEventRepository.class);
        when(controlEventRepo.appendPartitioned(any())).thenAnswer(
                inv -> List.of(inv.<ConversationControlEvent>getArgument(0)));
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        when(dispatcher.dispatch(any())).thenReturn(true);

        IngressSendRejectionNotifier notifier =
                new IngressSendRejectionNotifier(controlEventRepo, objectMapper, dispatcher);
        IngressEventListener listener = createListener(queue, groupFacade, historyRepo, notifier);

        Message prefix = groupMsg("srv-ok-0", "cli-ok-0", "u-ok", "crew");
        Message firstDenied = groupMsg("srv-bad-1", "cli-bad-1", "u-denied-1", "crew");
        Message suffixDenied = groupMsg("srv-bad-2", "cli-bad-2", "u-denied-2", "crew");

        BatchMessageProcessingException ex = assertThrows(
                BatchMessageProcessingException.class,
                () -> listener.onMessage(List.of(prefix, firstDenied, suffixDenied)));

        assertEquals(1, ex.getFailedIndex());
        assertTrue(ex.isNonRetryable());
        // 前序合法消息已完成定序落盘与扩散
        assertEquals(1L, prefix.getSeq());
        assertEquals(1, fanouts.size());
        assertEquals(List.of("srv-ok-0"), fanouts.get(0).getMessages().stream().map(Message::getServerMsgId).toList());

        // 仅最早拒绝下标 1 发出拒绝事件，下标 2 不得提前通知
        ArgumentCaptor<ConversationControlEvent> eventCaptor = ArgumentCaptor.forClass(ConversationControlEvent.class);
        verify(controlEventRepo, times(1)).appendPartitioned(eventCaptor.capture());
        assertEquals("send-rejected:srv-bad-1", eventCaptor.getValue().getEventId());
        assertEquals(List.of("u-denied-1"), eventCaptor.getValue().getTargetUserIds());
        verify(dispatcher, times(1)).dispatch(any());
    }

    @Test
    void committedReplayAfterSenderRemovedMustNotEmitRejectionEvent() {
        QueueAdapter queue = mock(QueueAdapter.class);
        GroupMembershipFacade groupFacade = mock(GroupMembershipFacade.class);
        GroupMessageSendPermissionResult denied = permissionResult("crew", 16L, List.of(
                GroupMessageSendPermissionDecision.of("u-old", GroupSendPermissionCode.NOT_MEMBER, 0L)));
        when(groupFacade.checkSendPermissions("crew", List.of("u-old"))).thenReturn(denied);

        Message replay = groupMsg("srv-replay-1", "cli-replay-1", "u-old", "crew");
        String fp = MessageSendFingerprint.resolvePayloadFingerprint(replay);
        MessageHistoryRepository.ClientMessageIdentity identity =
                new MessageHistoryRepository.ClientMessageIdentity("g:crew", "u-old", "cli-replay-1");

        MessageIdMapping mapping = new MessageIdMapping();
        mapping.setConversationId("g:crew");
        mapping.setSenderId("u-old");
        mapping.setClientMsgId("cli-replay-1");
        mapping.setServerMsgId("srv-replay-1");
        mapping.setSeq(9L);
        mapping.setSendTime(900_000L);
        mapping.setPayloadFingerprint(fp);

        MessageSlot slot = new MessageSlot();
        slot.setSeq(9L);
        slot.setServerMsgId("srv-replay-1");
        slot.setClientMsgId("cli-replay-1");
        slot.setSenderId("u-old");
        slot.setGroupId("crew");
        slot.setSessionType(ChatType.GROUP.getCode());
        slot.setContentType(ContentType.TEXT.getCode());
        slot.setContent("hi".getBytes(StandardCharsets.UTF_8));
        slot.setSendTime(900_000L);
        slot.setMembershipVersion(10L);

        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        when(historyRepo.findMappingsByClientIdentities(any())).thenReturn(Map.of(identity, mapping));
        when(historyRepo.commitBatch(anyList())).thenAnswer(inv -> {
            List<HistoryCommitInput> inputs = inv.getArgument(0);
            HistoryCommitInput input = inputs.get(0);
            return List.of(new HistoryCommitResult(
                    input.originalIndex(), "g:crew", "u-old", "cli-replay-1", "srv-replay-1",
                    9L, 900_000L, 10L, fp, HistoryCommitStatus.REPLAYED_EXISTING, slot));
        });

        ConversationControlEventRepository controlEventRepo = mock(ConversationControlEventRepository.class);
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        IngressSendRejectionNotifier notifier =
                new IngressSendRejectionNotifier(controlEventRepo, objectMapper, dispatcher);
        IngressEventListener listener = createListener(queue, groupFacade, historyRepo, notifier);

        listener.onMessage(List.of(replay));

        assertEquals(9L, replay.getSeq());
        assertEquals(10L, replay.getMembershipVersion());
        verify(controlEventRepo, never()).appendPartitioned(any());
        verify(dispatcher, never()).dispatch(any());
    }

    private IngressEventListener createListener(
            QueueAdapter queue,
            GroupMembershipFacade groupFacade,
            MessageHistoryRepository historyRepo,
            IngressSendRejectionNotifier notifier) {
        IngressEventListener listener = new IngressEventListener(
                new IngressPostCommitFanoutCoordinator(
                        new MessageProducer(queue, objectMapper, 786432),
                        new GroupFanoutPlanner(200, 10, 524288)),
                groupFacade,
                new DefaultMessagePolicyEngine(),
                mock(ConversationStateStore.class),
                mock(UserMaxSeqPersistenceWriter.class),
                acquiredInbox(),
                historyRepo,
                notifier,
                false);
        ReflectionTestUtils.setField(listener, "conversationService", mock(ConversationService.class));
        return listener;
    }

    private static GroupMessageSendPermissionResult permissionResult(
            String groupId,
            long membershipVersion,
            List<GroupMessageSendPermissionDecision> decisions) {
        GroupMessageSendPermissionResult result = new GroupMessageSendPermissionResult();
        result.setGroupId(groupId);
        result.setGroupType(GroupTypeEnum.NORMAL_GROUP);
        result.setMembershipVersion(membershipVersion);
        result.setDecisions(decisions);
        return result;
    }

    private static Message groupMsg(String serverMsgId, String clientMsgId, String senderId, String groupId) {
        Message msg = new Message();
        msg.setServerMsgId(serverMsgId);
        msg.setClientMsgId(clientMsgId);
        msg.setSenderId(senderId);
        msg.setGroupId(groupId);
        msg.setChatType(ChatType.GROUP);
        msg.setContentType(ContentType.TEXT);
        msg.setContent("hi".getBytes(StandardCharsets.UTF_8));
        msg.setSendTime(System.currentTimeMillis());
        msg.setCreateTime(msg.getSendTime());
        MessageOptions options = new MessageOptions();
        options.setNeedHistory(true);
        options.setNeedUnreadCount(true);
        options.setNeedOnlinePush(true);
        options.setNeedOfflinePush(false);
        options.setNotification(false);
        msg.setOptions(options);
        return msg;
    }

    private static IngressMessageInboxStore acquiredInbox() {
        IngressMessageInboxStore inbox = mock(IngressMessageInboxStore.class);
        when(inbox.claimBatch(anyList(), anyString(), anyLong())).thenAnswer(inv -> {
            List<IngressMessageInboxStore.ClaimRequest> requests = inv.getArgument(0);
            long leaseUntil = inv.<Long>getArgument(2) + 30_000L;
            return requests.stream()
                    .map(r -> new IngressMessageInboxStore.Claim(
                            r.key(), IngressMessageInboxStore.ClaimStatus.ACQUIRED, leaseUntil))
                    .toList();
        });
        return inbox;
    }

    private static MessageHistoryRepository stubSequentialRepo() {
        MessageHistoryRepository repo = mock(MessageHistoryRepository.class);
        AtomicLong seq = new AtomicLong(0L);
        when(repo.findMappingsByClientIdentities(any())).thenReturn(Map.of());
        when(repo.commitBatch(anyList())).thenAnswer(inv -> {
            List<HistoryCommitInput> inputs = inv.getArgument(0);
            List<HistoryCommitResult> results = new ArrayList<>(inputs.size());
            for (HistoryCommitInput input : inputs) {
                long assigned = seq.incrementAndGet();
                Message msg = input.message();
                results.add(new HistoryCommitResult(
                        input.originalIndex(),
                        input.conversationId(),
                        msg.getSenderId(),
                        msg.getClientMsgId(),
                        msg.getServerMsgId(),
                        assigned,
                        msg.getSendTime(),
                        input.candidateMembershipVersion(),
                        input.payloadFingerprint(),
                        HistoryCommitStatus.NEWLY_COMMITTED,
                        null));
            }
            return results;
        });
        return repo;
    }
}
