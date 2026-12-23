package com.cheeseocean.im.postmaster.service;

import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.group.GroupMemberPage;
import com.cheeseocean.im.common.api.protocol.ProtoEnvelopeMapper;
import com.cheeseocean.im.common.api.protocol.proto.ProtoServerEnvelope;
import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SuperGroupSeqNudgeServiceTest {

    @Test
    @SuppressWarnings("unchecked")
    void nudgeShouldSetDeliveryIdEncodeValidProtoMessageAndThrottleWithinWindow() {
        GroupMembershipFacade membershipFacade = mock(GroupMembershipFacade.class);
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        GroupMemberPage page = new GroupMemberPage();
        page.setUserIds(List.of("u1", "u2"));
        page.setHasMore(false);
        when(membershipFacade.loadGroupMembersPage(eq("grp-1"), eq(5L), anyLong(), anyString(), anyString(), anyInt()))
                .thenReturn(page);
        when(dispatcher.dispatchBatch(ArgumentMatchers.anyList()))
                .thenReturn(List.of(true, true));

        SuperGroupSeqNudgeService service = new SuperGroupSeqNudgeService(
                membershipFacade, dispatcher, true, 5_000L, 10, Runnable::run);

        service.nudgeIfDue("grp-1", "g:grp-1", 101L, 5L);
        // 节流窗口内再次触发必须被抑制。
        service.nudgeIfDue("grp-1", "g:grp-1", 102L, 5L);

        ArgumentCaptor<List<ControlNotificationReq>> captor = ArgumentCaptor.forClass(List.class);
        verify(dispatcher, times(1)).dispatchBatch(captor.capture());
        List<ControlNotificationReq> sent = captor.getValue();
        assertEquals(2, sent.size());
        for (ControlNotificationReq req : sent) {
            assertNotNull(req.getDeliveryId());
            assertFalse(req.getDeliveryId().isBlank());
            ProtoServerEnvelope proto = ProtoEnvelopeMapper.toProto(req.getEnvelope());
            assertTrue(proto.hasChatMessage());
            assertEquals(ContentType.SEQ_NUDGE.getCode(), proto.getChatMessage().getContentType());
            assertEquals(101L, proto.getChatMessage().getSeq());
            assertEquals("grp-1", proto.getChatMessage().getGroupId());
        }
    }

    @Test
    void repeatedNudgesWithSameMembershipVersionShouldReuseLocalMemberPageCache() throws Exception {
        GroupMembershipFacade membershipFacade = mock(GroupMembershipFacade.class);
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        GroupMemberPage page = new GroupMemberPage();
        page.setUserIds(List.of("u1", "u2"));
        page.setHasMore(false);
        when(membershipFacade.loadGroupMembersPage(eq("grp-cache"), eq(9L), anyLong(), anyString(), anyString(), anyInt()))
                .thenReturn(page);
        when(dispatcher.dispatchBatch(ArgumentMatchers.anyList()))
                .thenReturn(List.of(true, true));

        SuperGroupSeqNudgeService service = new SuperGroupSeqNudgeService(
                membershipFacade, dispatcher, true, 100L, 10, Runnable::run);

        service.nudgeIfDue("grp-cache", "g:grp-cache", 10L, 9L);
        Thread.sleep(130L);
        service.nudgeIfDue("grp-cache", "g:grp-cache", 11L, 9L);

        verify(dispatcher, times(2)).dispatchBatch(ArgumentMatchers.anyList());
        verify(membershipFacade, times(1))
                .loadGroupMembersPage(eq("grp-cache"), eq(9L), anyLong(), anyString(), anyString(), anyInt());
    }
}
