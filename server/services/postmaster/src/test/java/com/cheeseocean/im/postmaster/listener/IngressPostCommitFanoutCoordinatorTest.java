package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.event.GroupFanoutEvent;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.postmaster.sender.MessageProducer;
import com.cheeseocean.im.postmaster.service.GroupFanoutPlanner;
import com.cheeseocean.im.postmaster.service.SuperGroupSeqNudgeService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link IngressPostCommitFanoutCoordinator} 单元测试：覆盖分片、幂等 {@code jobId}、
 * 超级大群水位提示及单/批量发布分支。
 */
class IngressPostCommitFanoutCoordinatorTest {

    @Test
    void shouldSkipWhenGroupIdIsMissingOrBlank() {
        MessageProducer producer = mock(MessageProducer.class);
        GroupFanoutPlanner planner = mock(GroupFanoutPlanner.class);
        SuperGroupSeqNudgeService nudgeService = mock(SuperGroupSeqNudgeService.class);
        IngressPostCommitFanoutCoordinator coordinator =
                new IngressPostCommitFanoutCoordinator(producer, planner, nudgeService);

        List<KeyedMessage<GroupFanoutEvent>> target = new ArrayList<>();
        Message msg = groupMessage("srv-1", "crew", 10L);
        coordinator.collectGroupFanoutJobs(target, null, "g:crew", List.of(msg),
                GroupTypeEnum.NORMAL_GROUP, 1L, true);
        coordinator.collectGroupFanoutJobs(target, "   ", "g:crew", List.of(msg),
                GroupTypeEnum.SUPER_GROUP, 1L, false);

        assertTrue(target.isEmpty());
        verifyNoInteractions(planner, nudgeService, producer);
    }

    @Test
    void shouldRejectNormalGroupWithoutMembershipVersion() {
        IngressPostCommitFanoutCoordinator coordinator = new IngressPostCommitFanoutCoordinator(
                mock(MessageProducer.class),
                new GroupFanoutPlanner(200, 10, 524_288));

        Message msg = groupMessage("srv-1", "crew", 10L);
        List<KeyedMessage<GroupFanoutEvent>> target = new ArrayList<>();

        assertThrows(IllegalStateException.class, () -> coordinator.collectGroupFanoutJobs(
                target, "crew", "g:crew", List.of(msg), GroupTypeEnum.NORMAL_GROUP, 0L, false));
        assertTrue(target.isEmpty());
    }

    @Test
    void shouldPartitionNormalGroupMessagesAndProduceOrderIndependentJobId() {
        MessageProducer producer = mock(MessageProducer.class);
        GroupFanoutPlanner planner = new GroupFanoutPlanner(200, 2, 524_288);
        IngressPostCommitFanoutCoordinator coordinator =
                new IngressPostCommitFanoutCoordinator(producer, planner);

        Message m1 = groupMessage("srv-1", "crew", 1L);
        Message m2 = groupMessage("srv-2", "crew", 2L);
        Message m3 = groupMessage("srv-3", "crew", 3L);

        List<KeyedMessage<GroupFanoutEvent>> target = new ArrayList<>();
        coordinator.collectGroupFanoutJobs(
                target, "crew", "g:crew", List.of(m1, m2, m3), GroupTypeEnum.NORMAL_GROUP, 7L, true);

        assertEquals(2, target.size());
        assertEquals("g:crew", target.get(0).key());
        assertEquals("g:crew", target.get(1).key());
        assertEquals(7L, target.get(0).payload().getMembershipVersion());
        assertTrue(target.get(0).payload().isCreateConversation());
        assertEquals(2, target.get(0).payload().getMessages().size());
        assertEquals(1, target.get(1).payload().getMessages().size());

        String forwardJobId = coordinator.groupFanoutJobId("crew", "g:crew", 7L, List.of(m1, m2));
        String reversedJobId = coordinator.groupFanoutJobId("crew", "g:crew", 7L, List.of(m2, m1));
        assertEquals(forwardJobId, reversedJobId);
        assertEquals(forwardJobId, target.get(0).payload().getJobId());
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldTriggerSuperGroupNudgeWithMaxPositiveSeqAndUnwrapProvider() {
        SuperGroupSeqNudgeService nudgeService = mock(SuperGroupSeqNudgeService.class);
        ObjectProvider<SuperGroupSeqNudgeService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(nudgeService);
        IngressPostCommitFanoutCoordinator coordinator = new IngressPostCommitFanoutCoordinator(
                mock(MessageProducer.class),
                new GroupFanoutPlanner(200, 10, 524_288),
                provider);

        List<KeyedMessage<GroupFanoutEvent>> target = new ArrayList<>();
        Message m1 = groupMessage("srv-1", "super", 12L);
        Message m2 = groupMessage("srv-2", "super", 25L);
        Message m3 = groupMessage("srv-3", "super", null);

        coordinator.collectGroupFanoutJobs(
                target, "super", "g:super", List.of(m1, m2, m3), GroupTypeEnum.SUPER_GROUP, 9L, false);

        assertTrue(target.isEmpty());
        verify(nudgeService).nudgeIfDue("super", "g:super", 25L, 9L);
    }

    @Test
    void shouldSkipSuperGroupNudgeWhenAbsentOrNoPositiveSeq() {
        IngressPostCommitFanoutCoordinator withoutNudge = new IngressPostCommitFanoutCoordinator(
                mock(MessageProducer.class),
                new GroupFanoutPlanner(200, 10, 524_288),
                (ObjectProvider<SuperGroupSeqNudgeService>) null);
        withoutNudge.triggerSuperGroupNudge(
                "super", "g:super", List.of(groupMessage("srv-1", "super", 5L)), 1L);

        SuperGroupSeqNudgeService nudgeService = mock(SuperGroupSeqNudgeService.class);
        IngressPostCommitFanoutCoordinator withNudge = new IngressPostCommitFanoutCoordinator(
                mock(MessageProducer.class),
                new GroupFanoutPlanner(200, 10, 524_288),
                nudgeService);
        withNudge.triggerSuperGroupNudge("super", "g:super", List.of(), 1L);
        withNudge.triggerSuperGroupNudge("super", "g:super", null, 1L);
        withNudge.triggerSuperGroupNudge(
                "super", "g:super", List.of(groupMessage("srv-0", "super", 0L)), 1L);

        verifyNoInteractions(nudgeService);
    }

    @Test
    void shouldRoutePublishAllAcrossEmptySingleAndBatchFanoutJobs() {
        MessageProducer producer = mock(MessageProducer.class);
        IngressPostCommitFanoutCoordinator coordinator = new IngressPostCommitFanoutCoordinator(
                producer, new GroupFanoutPlanner(200, 10, 524_288));

        List<KeyedMessage<Message>> deliveries = List.of(
                new KeyedMessage<>("s:u1:u2", groupMessage("srv-d", "crew", 1L)));

        coordinator.publishAll(deliveries, List.of());
        verify(producer).publishBatch(deliveries);
        verify(producer, never()).publishGroupFanout(anyString(), any(GroupFanoutEvent.class));
        verify(producer, never()).publishGroupFanoutBatch(anyList());

        GroupFanoutEvent e1 = new GroupFanoutEvent();
        e1.setJobId("job-1");
        KeyedMessage<GroupFanoutEvent> job1 = new KeyedMessage<>("g:crew", e1);
        coordinator.publishAll(deliveries, List.of(job1));
        verify(producer).publishGroupFanout("g:crew", e1);

        GroupFanoutEvent e2 = new GroupFanoutEvent();
        e2.setJobId("job-2");
        List<KeyedMessage<GroupFanoutEvent>> twoJobs = List.of(job1, new KeyedMessage<>("g:crew", e2));
        coordinator.publishAll(deliveries, twoJobs);
        verify(producer).publishGroupFanoutBatch(twoJobs);
    }

    private static Message groupMessage(String serverMsgId, String groupId, Long seq) {
        Message msg = new Message();
        msg.setServerMsgId(serverMsgId);
        msg.setClientMsgId("cli-" + serverMsgId);
        msg.setSenderId("u1");
        msg.setGroupId(groupId);
        msg.setChatType(ChatType.GROUP);
        msg.setContentType(ContentType.TEXT);
        msg.setContent("hello".getBytes(StandardCharsets.UTF_8));
        msg.setSeq(seq);
        msg.setSendTime(1_000_000L);
        return msg;
    }
}
