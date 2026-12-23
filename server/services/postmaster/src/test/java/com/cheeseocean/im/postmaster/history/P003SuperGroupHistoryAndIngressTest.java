package com.cheeseocean.im.postmaster.history;

import com.cheeseocean.im.common.api.dto.conversation.MemberVersionRange;
import com.cheeseocean.im.common.api.dto.message.HistoryMessage;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SeqRangePage;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.GroupSendPermissionCode;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.enums.MessagePreviewType;
import com.cheeseocean.im.common.api.permission.ConversationPermissionService;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionDecision;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionResult;
import com.cheeseocean.im.common.api.permission.PermissionCheckResult;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.history.HistoryCommitInput;
import com.cheeseocean.im.common.core.history.HistoryCommitResult;
import com.cheeseocean.im.common.core.history.HistoryCommitStatus;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.store.idempotency.ingress.IngressMessageInboxStore;
import com.cheeseocean.im.postmaster.listener.IngressEventListener;
import com.cheeseocean.im.postmaster.listener.IngressPostCommitFanoutCoordinator;
import com.cheeseocean.im.postmaster.sender.MessageProducer;
import com.cheeseocean.im.postmaster.service.DefaultMessagePolicyEngine;
import com.cheeseocean.im.postmaster.service.GroupFanoutPlanner;
import com.cheeseocean.im.postmaster.service.GroupMembershipFacade;
import com.cheeseocean.im.postmaster.service.UserMaxSeqPersistenceWriter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 验证 postmaster 历史查询对清空下界 {@code minSeq}、多区间成员版本与未落盘空页的保护语义。
 *
 * @author xxxcrel
 */
class P003SuperGroupHistoryAndIngressTest {

    @Test
    void getConversationMessagesShouldApplyMinSeqAndVisibleVersionRangesFromPermission() {
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        MessagePreviewResolver previewResolver = mock(MessagePreviewResolver.class);
        when(previewResolver.resolve(any(), any())).thenReturn(
                new MessagePreviewResolver.Preview("hello", MessagePreviewType.TEXT));

        List<MemberVersionRange> ranges = List.of(
                new MemberVersionRange(1L, 2L),
                new MemberVersionRange(4L, Long.MAX_VALUE));
        ConversationPermissionService permissionService = mock(ConversationPermissionService.class);
        when(permissionService.check(any())).thenReturn(PermissionCheckResult.allow(100L, ranges));

        MessageSlot slot103 = groupSlot(103L, 4L);
        when(historyRepo.findRecentMessages("g:super", 20, 100L, ranges)).thenReturn(List.of(slot103));
        when(historyRepo.findRevokedMutations(List.of("srv-103"))).thenReturn(List.of());

        MessageHistoryQueryServiceImpl service = new MessageHistoryQueryServiceImpl(historyRepo, previewResolver);
        ReflectionTestUtils.setField(service, "conversationPermissionService", permissionService);

        SessionPrincipal session = new SessionPrincipal();
        session.setUserId("u2");
        List<HistoryMessage> messages = service.getConversationMessages(session, "g:super", 20);

        assertEquals(1, messages.size());
        assertEquals(103L, messages.get(0).getSequence());
        verify(historyRepo).findRecentMessages("g:super", 20, 100L, ranges);
    }

    @Test
    void pullMessagesPageWithVersionRangesShouldKeepIncompleteWhenCommittedMaxSeqLagsBehindRequestedEndSeq() {
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        when(historyRepo.findCommittedMaxSeq("g:super")).thenReturn(100L);

        List<MemberVersionRange> ranges = List.of(new MemberVersionRange(1L, Long.MAX_VALUE));
        MessageHistoryQueryServiceImpl service = new MessageHistoryQueryServiceImpl(
                historyRepo, mock(MessagePreviewResolver.class));

        SeqRangePage page = service.pullMessagesPageBySeqRange("g:super", 101L, 101L, 50, ranges);

        assertTrue(page.getMessages().isEmpty());
        assertEquals(100L, page.getCoveredEndSeq());
        assertEquals(101L, page.getNextBeginSeq());
        assertFalse(page.isCompleted());
        verify(historyRepo).findCommittedMaxSeq("g:super");
        verify(historyRepo, never()).findMessagesBySeqRange(anyString(), anyLong(), anyLong(), anyInt(), anyList());
    }

    @Test
    void pullMessagesPageShouldFailClosedWhenVersionRangesIsEmptyList() {
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        MessageHistoryQueryServiceImpl service = new MessageHistoryQueryServiceImpl(historyRepo, mock(MessagePreviewResolver.class));

        SeqRangePage page = service.pullMessagesPageBySeqRange("g:super", 1L, 100L, 50, List.of());

        assertTrue(page.getMessages().isEmpty());
        assertTrue(page.isCompleted());
        verifyNoInteractions(historyRepo);
        assertEquals(0L, service.findMaxPersistedSeq("g:super", List.of()));
        assertEquals(0L, service.countUnreadMessages("g:super", "u1", 0L, 100L, List.of()));
    }

    @Test
    void pullMessagesPageWithVersionRangesShouldForwardRangesAndReturnPersistedMessages() {
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        List<MemberVersionRange> ranges = List.of(
                new MemberVersionRange(1L, 2L),
                new MemberVersionRange(4L, Long.MAX_VALUE));
        when(historyRepo.findCommittedMaxSeq("g:super")).thenReturn(103L);
        when(historyRepo.findMessagesBySeqRange("g:super", 100L, 103L, 50, ranges))
                .thenReturn(new MessageHistoryRepository.MessageRangeSlice(
                        List.of(groupSlot(100L, 1L), groupSlot(103L, 4L)), 103L, true, 1));
        when(historyRepo.findRevokedMutations(anyList())).thenReturn(List.of());

        MessageHistoryQueryServiceImpl service = new MessageHistoryQueryServiceImpl(historyRepo, mock(MessagePreviewResolver.class));
        SeqRangePage page = service.pullMessagesPageBySeqRange("g:super", 100L, 103L, 50, ranges);

        assertEquals(List.of(100L, 103L), page.getMessages().stream().map(Message::getSeq).toList());
        assertEquals(List.of(1L, 4L), page.getMessages().stream().map(Message::getMembershipVersion).toList());
        assertEquals(103L, page.getCoveredEndSeq());
        assertTrue(page.isCompleted());
        verify(historyRepo).findMessagesBySeqRange("g:super", 100L, 103L, 50, ranges);
    }

    @Test
    @SuppressWarnings("unchecked")
    void ingressSuperGroupMessageShouldStampMembershipVersionAndAdvancePublishedProgress() {
        QueueAdapter queue = mock(QueueAdapter.class);
        GroupMembershipFacade groupFacade = mock(GroupMembershipFacade.class);
        GroupMessageSendPermissionResult permResult = new GroupMessageSendPermissionResult();
        permResult.setGroupId("super");
        permResult.setGroupType(GroupTypeEnum.SUPER_GROUP);
        permResult.setMembershipVersion(7L);
        permResult.setDecisions(List.of(
                GroupMessageSendPermissionDecision.of("u1", GroupSendPermissionCode.ALLOWED, 0L)));
        when(groupFacade.checkSendPermissions("super", List.of("u1"))).thenReturn(permResult);

        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        when(historyRepo.commitBatch(anyList())).thenAnswer(inv -> {
            List<HistoryCommitInput> inputs = inv.getArgument(0);
            HistoryCommitInput input = inputs.get(0);
            Message m = input.message();
            return List.of(new HistoryCommitResult(
                    input.originalIndex(),
                    input.conversationId(),
                    m.getSenderId(),
                    m.getClientMsgId(),
                    m.getServerMsgId(),
                    101L,
                    m.getSendTime() == null ? 0L : m.getSendTime(),
                    input.candidateMembershipVersion(),
                    input.payloadFingerprint(),
                    HistoryCommitStatus.NEWLY_COMMITTED,
                    null));
        });

        ConversationStateStore state = mock(ConversationStateStore.class);
        UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        IngressMessageInboxStore inbox = mock(IngressMessageInboxStore.class);
        when(inbox.claimBatch(anyList(), anyString(), anyLong())).thenAnswer(inv -> {
            List<IngressMessageInboxStore.ClaimRequest> requests = inv.getArgument(0);
            long leaseUntil = inv.<Long>getArgument(2) + 30_000L;
            return requests.stream()
                    .map(req -> new IngressMessageInboxStore.Claim(
                            req.key(), IngressMessageInboxStore.ClaimStatus.ACQUIRED, leaseUntil))
                    .toList();
        });

        IngressEventListener listener = new IngressEventListener(
                new IngressPostCommitFanoutCoordinator(
                        new MessageProducer(queue, new ObjectMapper(), 786432),
                        new GroupFanoutPlanner(200, 10, 524288)),
                groupFacade,
                new DefaultMessagePolicyEngine(),
                state,
                writer,
                inbox,
                historyRepo,
                false);

        Message msg = new Message();
        msg.setServerMsgId("srv-sg-101");
        msg.setClientMsgId("cli-sg-101");
        msg.setSenderId("u1");
        msg.setGroupId("super");
        msg.setChatType(ChatType.GROUP);
        msg.setContentType(ContentType.TEXT);
        msg.setContent("super hi".getBytes(StandardCharsets.UTF_8));
        msg.setSendTime(System.currentTimeMillis());

        listener.onMessage(List.of(msg));

        ArgumentCaptor<List<HistoryCommitInput>> commitCaptor = ArgumentCaptor.forClass((Class) List.class);
        verify(historyRepo).commitBatch(commitCaptor.capture());
        List<HistoryCommitInput> committedInputs = commitCaptor.getValue();
        assertEquals(1, committedInputs.size());
        assertEquals("g:super", committedInputs.get(0).conversationId());
        assertEquals(7L, committedInputs.get(0).candidateMembershipVersion());
        assertEquals(101L, msg.getSeq());
        assertEquals(7L, msg.getMembershipVersion());

        verify(state).advanceConversationPublished("g:super", 101L, 7L);
        verify(queue, never()).send(eq(TopicNames.GROUP_FANOUT), anyString(), any());
    }

    private static MessageSlot groupSlot(long seq, long membershipVersion) {
        MessageSlot slot = new MessageSlot();
        slot.setSeq(seq);
        slot.setServerMsgId("srv-" + seq);
        slot.setClientMsgId("cli-" + seq);
        slot.setSenderId("u1");
        slot.setGroupId("super");
        slot.setSessionType(ChatType.GROUP.getCode());
        slot.setContentType(ContentType.TEXT.getCode());
        slot.setContent("hello".getBytes(StandardCharsets.UTF_8));
        slot.setMembershipVersion(membershipVersion);
        return slot;
    }
}
