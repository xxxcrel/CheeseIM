package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.event.GroupFanoutEvent;
import com.cheeseocean.im.common.api.group.GroupFanoutReceivePermissionResult;
import com.cheeseocean.im.common.api.group.GroupMemberPage;
import com.cheeseocean.im.common.core.queue.BatchMessageProcessingException;
import com.cheeseocean.im.postmaster.sender.MessageProducer;
import com.cheeseocean.im.postmaster.service.GroupFanoutPlanner;
import com.cheeseocean.im.postmaster.service.GroupMembershipFacade;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 普通群扇出监听器批内自适应合并单测。
 *
 * @author xxxcrel
 */
class GroupFanoutEventListenerTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @SuppressWarnings("unchecked")
    void sameGroupAndVersionEventsShouldMergeIntoSingleFanoutCallPreservingOrder() throws Exception {
        GroupMembershipFacade membershipFacade = mock(GroupMembershipFacade.class);
        GroupFanoutPlanner planner = new GroupFanoutPlanner(500, 50, 524_288);
        MessageProducer messageProducer = mock(MessageProducer.class);

        GroupMemberPage page = new GroupMemberPage();
        page.setUserIds(List.of("u1", "u2", "u3"));
        page.setHasMore(false);
        when(membershipFacade.loadGroupMembersPage(eq("crew"), eq(7L), anyLong(), anyString(), anyString(), anyInt()))
                .thenReturn(page);
        when(membershipFacade.checkFanoutReceivePermissions("crew", 7L, List.of("u1", "u2", "u3")))
                .thenReturn(new GroupFanoutReceivePermissionResult(7L, List.of("u1", "u2", "u3")));

        GroupFanoutEventListener listener = new GroupFanoutEventListener(
                objectMapper, membershipFacade, planner, messageProducer, 500);

        List<byte[]> payloads = List.of(
                payload("job-1", "crew", "g:crew", 7L, 101L),
                payload("job-2", "crew", "g:crew", 7L, 102L),
                payload("job-3", "crew", "g:crew", 7L, 103L),
                payload("job-4", "crew", "g:crew", 7L, 104L),
                payload("job-5", "crew", "g:crew", 7L, 105L));

        listener.onBatch(payloads);

        verify(membershipFacade, times(1))
                .loadGroupMembersPage(eq("crew"), eq(7L), anyLong(), anyString(), anyString(), anyInt());
        verify(membershipFacade, times(1))
                .checkFanoutReceivePermissions("crew", 7L, List.of("u1", "u2", "u3"));

        ArgumentCaptor<List<Message>> messagesCaptor = ArgumentCaptor.forClass(List.class);
        verify(messageProducer, times(1)).publishForTargets(messagesCaptor.capture(), anyList());
        assertEquals(List.of(101L, 102L, 103L, 104L, 105L),
                messagesCaptor.getValue().stream().map(Message::getSeq).toList());
    }

    @Test
    void differentGroupOrMembershipVersionShouldNotMerge() throws Exception {
        GroupMembershipFacade membershipFacade = mock(GroupMembershipFacade.class);
        GroupFanoutPlanner planner = new GroupFanoutPlanner(500, 50, 524_288);
        MessageProducer messageProducer = mock(MessageProducer.class);

        GroupMemberPage page = new GroupMemberPage();
        page.setUserIds(List.of("u1", "u2"));
        page.setHasMore(false);
        when(membershipFacade.loadGroupMembersPage(anyString(), anyLong(), anyLong(), anyString(), anyString(), anyInt()))
                .thenReturn(page);
        when(membershipFacade.checkFanoutReceivePermissions(anyString(), anyLong(), anyList()))
                .thenAnswer(inv -> new GroupFanoutReceivePermissionResult(inv.getArgument(1), List.of("u1", "u2")));

        GroupFanoutEventListener listener = new GroupFanoutEventListener(
                objectMapper, membershipFacade, planner, messageProducer, 500);

        List<byte[]> payloads = List.of(
                payload("job-1", "crew", "g:crew", 1L, 10L),
                payload("job-2", "crew", "g:crew", 2L, 11L),
                payload("job-3", "other", "g:other", 1L, 12L));

        listener.onBatch(payloads);

        verify(membershipFacade, times(3))
                .loadGroupMembersPage(anyString(), anyLong(), anyLong(), anyString(), anyString(), anyInt());
        verify(membershipFacade, times(3))
                .checkFanoutReceivePermissions(anyString(), anyLong(), anyList());
        verify(messageProducer, times(3)).publishForTargets(anyList(), anyList());
    }

    @Test
    @SuppressWarnings("unchecked")
    void malformedSinglePayloadShouldFlushEarlierValidEventsThenThrowNonRetryableWithExactIndex() throws Exception {
        GroupMembershipFacade membershipFacade = mock(GroupMembershipFacade.class);
        GroupFanoutPlanner planner = new GroupFanoutPlanner(500, 50, 524_288);
        MessageProducer messageProducer = mock(MessageProducer.class);

        GroupMemberPage page = new GroupMemberPage();
        page.setUserIds(List.of("u1", "u2"));
        page.setHasMore(false);
        when(membershipFacade.loadGroupMembersPage(eq("crew"), eq(1L), anyLong(), anyString(), anyString(), anyInt()))
                .thenReturn(page);
        when(membershipFacade.checkFanoutReceivePermissions("crew", 1L, List.of("u1", "u2")))
                .thenReturn(new GroupFanoutReceivePermissionResult(1L, List.of("u1", "u2")));

        GroupFanoutEventListener listener = new GroupFanoutEventListener(
                objectMapper, membershipFacade, planner, messageProducer, 500);

        List<byte[]> payloads = List.of(
                payload("job-1", "crew", "g:crew", 1L, 10L),
                "{bad-json".getBytes(StandardCharsets.UTF_8),
                payload("job-3", "crew", "g:crew", 1L, 12L));

        BatchMessageProcessingException exception = assertThrows(
                BatchMessageProcessingException.class,
                () -> listener.onBatch(payloads));
        assertEquals(1, exception.getFailedIndex());
        org.junit.jupiter.api.Assertions.assertTrue(exception.isNonRetryable());
        ArgumentCaptor<List<Message>> messagesCaptor = ArgumentCaptor.forClass(List.class);
        verify(messageProducer, times(1)).publishForTargets(messagesCaptor.capture(), anyList());
        assertEquals(List.of(10L), messagesCaptor.getValue().stream().map(Message::getSeq).toList());
    }

    private byte[] payload(String jobId, String groupId, String conversationId, long version, long seq) throws Exception {
        Message message = new Message();
        message.setClientMsgId("c-" + seq);
        message.setServerMsgId("s-" + seq);
        message.setConversationId(conversationId);
        message.setSeq(seq);
        message.setSenderId("u1");

        GroupFanoutEvent event = new GroupFanoutEvent();
        event.setJobId(jobId);
        event.setGroupId(groupId);
        event.setConversationId(conversationId);
        event.setMembershipVersion(version);
        event.setMessages(List.of(message));
        return objectMapper.writeValueAsBytes(event);
    }
}
