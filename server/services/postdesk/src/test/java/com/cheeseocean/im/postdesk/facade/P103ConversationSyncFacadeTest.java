package com.cheeseocean.im.postdesk.facade;

import com.cheeseocean.im.common.api.conversation.ConversationControlEventQueryService;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.ConversationSyncService;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.dto.conversation.ConversationMaxSeqPage;
import com.cheeseocean.im.common.api.dto.conversation.ConversationReadSnapshot;
import com.cheeseocean.im.common.api.dto.conversation.ConversationReadSnapshotPage;
import com.cheeseocean.im.common.api.dto.conversation.PullMessages;
import com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.SessionStatus;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.group.GroupMembershipQueryService;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.api.message.MessageMutationService;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.api.user.UserInfoService;
import com.cheeseocean.im.postdesk.model.request.PullMessagesRequest;
import com.cheeseocean.im.postdesk.model.request.SeqRangeItemRequest;
import com.cheeseocean.im.postdesk.model.response.ConversationMaxSeqPageResponse;
import com.cheeseocean.im.postdesk.model.response.ConversationReadSnapshotPageResponse;
import com.cheeseocean.im.postdesk.model.response.ConversationReadSnapshotResponse;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P1-03 反例测试：验证显式会话 ID 超限与超 50 区间补拉不得静默截断。
 */
class P103ConversationSyncFacadeTest {

    @Test
    void explicitConversationIdsOver200MustRejectInsteadOfSilentlyTruncating() {
        ConversationSyncService syncService = mock(ConversationSyncService.class);
        ConversationFacade facade = createFacade(syncService);

        List<String> ids = new ArrayList<>(205);
        for (int i = 0; i < 205; i++) {
            ids.add("s:u1:peer-" + i);
        }

        BusinessException maxSeqEx = assertThrows(BusinessException.class,
                () -> facade.getConversationMaxSeqs(session("u1"), ids),
                "显式传入超过 200 个会话 ID 不得静默截断，应明确拒绝并引导分页");
        assertEquals(ErrorCode.INVALID_PARAM, maxSeqEx.getErrorCode());

        BusinessException snapEx = assertThrows(BusinessException.class,
                () -> facade.getConversationReadSnapshots(session("u1"), ids),
                "读快照显式传入超过 200 个会话 ID 不得静默截断");
        assertEquals(ErrorCode.INVALID_PARAM, snapEx.getErrorCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void pullMessagesOver50RangesMustNotSilentlyDropTailRangesBeforeSyncService() {
        ConversationSyncService syncService = mock(ConversationSyncService.class);
        when(syncService.pullMessagesBySeqRanges(eq("u1"), anyList(), anyInt())).thenReturn(new PullMessages());
        ConversationFacade facade = createFacade(syncService);

        List<SeqRangeItemRequest> items = new ArrayList<>(55);
        for (int i = 0; i < 55; i++) {
            SeqRangeItemRequest item = new SeqRangeItemRequest();
            item.setConversationId("s:u1:peer-" + i);
            item.setBeginSeq(1L);
            item.setEndSeq(10L);
            items.add(item);
        }
        PullMessagesRequest req = new PullMessagesRequest();
        req.setRanges(items);
        req.setLimitPerConversation(20);

        facade.pullMessages(session("u1"), req);

        ArgumentCaptor<List<SeqRangeRequest>> captor = ArgumentCaptor.forClass(List.class);
        verify(syncService).pullMessagesBySeqRanges(eq("u1"), captor.capture(), eq(20));
        assertEquals(55, captor.getValue().size(),
                "超出 50 个会话区间不得在 facade 层静默丢弃，必须交由同步服务标记 completed=false 交由客户端续拉");
    }

    @Test
    void pagedMaxSeqsAndReadSnapshotsShouldMapCursorAndCalibrationPendingFlag() {
        ConversationSyncService syncService = mock(ConversationSyncService.class);
        ConversationMaxSeqPage maxSeqPage = new ConversationMaxSeqPage();
        Map<String, Long> maxMap = new LinkedHashMap<>();
        maxMap.put("s:u1:c1", 10L);
        maxSeqPage.setMaxSeqs(maxMap);
        maxSeqPage.setNextCursor("1000|s:u1:c1");
        maxSeqPage.setHasMore(true);
        when(syncService.getConversationMaxSeqsPage("u1", null, null, 50)).thenReturn(maxSeqPage);

        ConversationReadSnapshot snap = new ConversationReadSnapshot();
        snap.setConversationId("s:u1:c21");
        snap.setReadSeq(2L);
        snap.setMaxSeq(10L);
        snap.setUnreadCount(8L);
        snap.setUnreadPendingCalibration(true);
        snap.setPeerDeliveredSeq(9L);
        ConversationReadSnapshotPage snapPage = new ConversationReadSnapshotPage();
        snapPage.setSnapshots(Map.of("s:u1:c21", snap));
        snapPage.setNextCursor("100|s:u1:c21");
        snapPage.setHasMore(true);
        when(syncService.getConversationReadSnapshotsPage("u1", null, "200|s:u1:c20", 50)).thenReturn(snapPage);
        when(syncService.getConversationReadSnapshots("u1", List.of("s:u1:c21")))
                .thenReturn(Map.of("s:u1:c21", snap));

        ConversationFacade facade = createFacade(syncService);
        ConversationMaxSeqPageResponse maxResp = facade.getConversationMaxSeqsPage(session("u1"), null, null, 0);
        assertEquals(1, maxResp.getItems().size());
        assertEquals("1000|s:u1:c1", maxResp.getNextCursor());
        assertTrue(maxResp.isHasMore());

        List<ConversationReadSnapshotResponse> directSnaps =
                facade.getConversationReadSnapshots(session("u1"), List.of("s:u1:c21"));
        assertEquals(1, directSnaps.size());
        assertEquals(9L, directSnaps.get(0).getPeerDeliveredSeq());

        ConversationReadSnapshotPageResponse snapResp =
                facade.getConversationReadSnapshotsPage(session("u1"), null, "200|s:u1:c20", 50);
        assertEquals(1, snapResp.getItems().size());
        assertTrue(snapResp.getItems().get(0).isUnreadPendingCalibration());
        assertEquals(9L, snapResp.getItems().get(0).getPeerDeliveredSeq());
        assertEquals("100|s:u1:c21", snapResp.getNextCursor());
        assertTrue(snapResp.isHasMore());
    }

    private static ConversationFacade createFacade(ConversationSyncService syncService) {
        return new ConversationFacade(
                mock(ConversationService.class),
                syncService,
                mock(ReadStateService.class),
                mock(MessageHistoryQueryService.class),
                mock(ConversationControlEventQueryService.class),
                mock(UserInfoService.class),
                mock(GroupMembershipQueryService.class),
                mock(MessageMutationService.class));
    }

    private static SessionPrincipal session(String userId) {
        SessionPrincipal session = new SessionPrincipal();
        session.setUserId(userId);
        session.setStatus(SessionStatus.ACTIVE);
        return session;
    }
}
