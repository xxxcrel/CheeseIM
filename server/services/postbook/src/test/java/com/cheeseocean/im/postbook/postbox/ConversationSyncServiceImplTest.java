package com.cheeseocean.im.postbook.postbox;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.dto.conversation.ConversationReadSnapshot;
import com.cheeseocean.im.common.api.dto.conversation.ConversationReadSnapshotPage;
import com.cheeseocean.im.common.api.dto.conversation.PullMessages;
import com.cheeseocean.im.common.api.dto.conversation.ReadSeqUpdate;
import com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SeqRangePage;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.store.delivery.DeliveryStateStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class ConversationSyncServiceImplTest {

    @Test
    void getConversationMaxSeqsShouldPreferUserHotState() {
        ConversationService                 conversationService = mock(ConversationService.class);
        UserConversationSyncPointRepository syncPointRepository = mock(UserConversationSyncPointRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQueryService = mock(MessageHistoryQueryService.class);
        ReadStateService readStateService = mock(ReadStateService.class);

        UserConversation conversation = new UserConversation();
        conversation.setConversationId("s:u100:u200");
        when(conversationService.getAllConversations("u100"))
                .thenReturn(List.of(conversation));
        when(stateStore.getConversationPublished("s:u100:u200"))
                .thenReturn(new ConversationStateStore.PublishedProgress(12L, 0L));

        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(
                conversationService,
                syncPointRepository,
                stateStore,
                historyQueryService,
                readStateService
        );

        Map<String, Long> result = service.getConversationMaxSeqs("u100", List.of());

        assertEquals(12L, result.get("s:u100:u200"));
    }

    @Test
    void getConversationMaxSeqsShouldTreatNullConversationIdsAsEmpty() {
        ConversationService                 conversationService = mock(ConversationService.class);
        UserConversationSyncPointRepository syncPointRepository = mock(UserConversationSyncPointRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQueryService = mock(MessageHistoryQueryService.class);
        ReadStateService readStateService = mock(ReadStateService.class);

        when(conversationService.getConversationIds("u100")).thenReturn(null);

        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(
                conversationService,
                syncPointRepository,
                stateStore,
                historyQueryService,
                readStateService
        );

        Map<String, Long> result = service.getConversationMaxSeqs("u100", List.of());

        assertTrue(result.isEmpty());
    }

    @Test
    void pullMessagesBySeqRangesShouldReturnMessagesAndCompletedState() {
        ConversationService                 conversationService = mock(ConversationService.class);
        UserConversationSyncPointRepository syncPointRepository = mock(UserConversationSyncPointRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQueryService = mock(MessageHistoryQueryService.class);
        ReadStateService readStateService = mock(ReadStateService.class);

        UserConversation conversation = new UserConversation();
        conversation.setOwnerUserId("u100");
        conversation.setConversationId("s:u100:u200");
        when(conversationService.getConversations("u100", List.of("s:u100:u200"))).thenReturn(List.of(conversation));
        when(stateStore.getConversationPublished("s:u100:u200"))
                .thenReturn(new ConversationStateStore.PublishedProgress(20L, 0L));
        SeqRangePage page = new SeqRangePage();
        page.setMessages(List.of(message(11L), message(12L)));
        page.setCoveredEndSeq(12L);
        page.setNextBeginSeq(13L);
        page.setCompleted(true);
        when(historyQueryService.pullMessagesPageBySeqRange("s:u100:u200", 11L, 15L, 10))
                .thenReturn(page);

        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(
                conversationService,
                syncPointRepository,
                stateStore,
                historyQueryService,
                readStateService
        );

        SeqRangeRequest range = new SeqRangeRequest();
        range.setConversationId("s:u100:u200");
        range.setBeginSeq(11L);
        range.setEndSeq(15L);
        PullMessages response = service.pullMessagesBySeqRanges("u100", List.of(range), 10);

        assertEquals(2, response.getMessagesByConversation().get("s:u100:u200").size());
        assertEquals(12L, response.getEndSeqByConversation().get("s:u100:u200"));
        assertTrue(response.getCompletedByConversation().get("s:u100:u200"));
    }

    @Test
    void coldPersonalWatermarkShouldDiscoverCommittedTailBeforePull() {
        ConversationService conversationService = mock(ConversationService.class);
        UserConversationSyncPointRepository syncPointRepository = mock(UserConversationSyncPointRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQueryService = mock(MessageHistoryQueryService.class);
        ReadStateService readStateService = mock(ReadStateService.class);
        String conversationId = "s:u100:u200";

        UserConversation conversation = new UserConversation();
        conversation.setOwnerUserId("u100");
        conversation.setConversationId(conversationId);
        when(conversationService.getConversations("u100", List.of(conversationId))).thenReturn(List.of(conversation));
        when(stateStore.getConversationPublished(conversationId)).thenReturn(null);
        UserConversationSyncPoint syncPoint = new UserConversationSyncPoint();
        syncPoint.setUserId("u100");
        syncPoint.setConversationId(conversationId);
        syncPoint.setMaxSeq(100L);
        when(syncPointRepository.findByIds("u100", List.of(conversationId))).thenReturn(List.of(syncPoint));
        when(historyQueryService.findMaxPersistedSeq(conversationId, null)).thenReturn(101L);

        SeqRangePage page = new SeqRangePage();
        page.setMessages(List.of(message(101L)));
        page.setCoveredEndSeq(101L);
        page.setNextBeginSeq(102L);
        page.setCompleted(true);
        when(historyQueryService.pullMessagesPageBySeqRange(conversationId, 101L, 101L, 10)).thenReturn(page);

        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(
                conversationService, syncPointRepository, stateStore, historyQueryService, readStateService);
        SeqRangeRequest range = new SeqRangeRequest();
        range.setConversationId(conversationId);
        range.setBeginSeq(101L);
        range.setEndSeq(101L);

        PullMessages response = service.pullMessagesBySeqRanges("u100", List.of(range), 10);

        assertEquals(List.of(101L), response.getMessagesByConversation().get(conversationId).stream()
                .map(Message::getSeq).toList());
        assertTrue(response.getCompletedByConversation().get(conversationId));
        verify(historyQueryService).findMaxPersistedSeq(conversationId, null);
    }

    @Test
    void pullMessagesBySeqRangesShouldTreatNullVisibleConversationsAsEmpty() {
        ConversationService                 conversationService = mock(ConversationService.class);
        UserConversationSyncPointRepository syncPointRepository = mock(UserConversationSyncPointRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQueryService = mock(MessageHistoryQueryService.class);
        ReadStateService readStateService = mock(ReadStateService.class);

        when(conversationService.getConversations("u100", List.of("s:u100:u200"))).thenReturn(null);

        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(
                conversationService,
                syncPointRepository,
                stateStore,
                historyQueryService,
                readStateService
        );

        SeqRangeRequest range = new SeqRangeRequest();
        range.setConversationId("s:u100:u200");
        range.setBeginSeq(11L);
        range.setEndSeq(15L);
        PullMessages response = service.pullMessagesBySeqRanges("u100", List.of(range), 10);

        assertTrue(response.getMessagesByConversation().get("s:u100:u200").isEmpty());
        assertEquals(10L, response.getEndSeqByConversation().get("s:u100:u200"));
        assertTrue(response.getCompletedByConversation().get("s:u100:u200"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"g:group-a", "ng:group-a"})
    void pullMessagesShouldRejectGroupViewFilteredOutByConversationService(String conversationId) {
        ConversationService conversationService = mock(ConversationService.class);
        MessageHistoryQueryService historyQueryService = mock(MessageHistoryQueryService.class);
        when(conversationService.getConversations("u100", List.of(conversationId)))
                .thenReturn(List.of());
        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(
                conversationService,
                mock(UserConversationSyncPointRepository.class),
                mock(ConversationStateStore.class),
                historyQueryService,
                mock(ReadStateService.class));
        SeqRangeRequest range = new SeqRangeRequest();
        range.setConversationId(conversationId);
        range.setBeginSeq(1L);
        range.setEndSeq(10L);

        PullMessages response = service.pullMessagesBySeqRanges("u100", List.of(range), 10);

        assertTrue(response.getMessagesByConversation().get(conversationId).isEmpty());
        Mockito.verifyNoInteractions(historyQueryService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"g:group-a", "ng:group-a"})
    void pullMessagesShouldKeepGroupAndGroupNotificationReadableForCurrentMember(String conversationId) {
        ConversationService conversations = mock(ConversationService.class);
        ConversationStateStore hot = mock(ConversationStateStore.class);
        MessageHistoryQueryService history = mock(MessageHistoryQueryService.class);
        UserConversation view = new UserConversation();
        view.setConversationId(conversationId);
        when(conversations.getConversations("u100", List.of(conversationId))).thenReturn(List.of(view));
        when(hot.getConversationPublished(conversationId))
                .thenReturn(new ConversationStateStore.PublishedProgress(10L, 0L));
        SeqRangePage page = new SeqRangePage();
        page.setMessages(List.of());
        page.setCoveredEndSeq(10L);
        page.setNextBeginSeq(11L);
        page.setCompleted(true);
        when(history.pullMessagesPageBySeqRange(conversationId, 1L, 10L, 10)).thenReturn(page);
        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(conversations,
                mock(UserConversationSyncPointRepository.class), hot,
                history, mock(ReadStateService.class));
        SeqRangeRequest range = new SeqRangeRequest();
        range.setConversationId(conversationId);
        range.setBeginSeq(1L);
        range.setEndSeq(10L);

        service.pullMessagesBySeqRanges("u100", List.of(range), 10);

        Mockito.verify(history).pullMessagesPageBySeqRange(conversationId, 1L, 10L, 10);
    }

    @Test
    void ackReadSeqShouldDelegateToReadStateService() {
        ConversationService                 conversationService = mock(ConversationService.class);
        UserConversationSyncPointRepository syncPointRepository = mock(UserConversationSyncPointRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQueryService = mock(MessageHistoryQueryService.class);
        ReadStateService readStateService = mock(ReadStateService.class);

        ReadSeqUpdate expected = new ReadSeqUpdate();
        expected.setConversationId("s:u100:u200");
        expected.setReadSeq(9L);
        expected.setChanged(true);
        when(readStateService.acknowledge("u100", "s:u100:u200", 9L)).thenReturn(expected);

        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(
                conversationService,
                syncPointRepository,
                stateStore,
                historyQueryService,
                readStateService
        );

        ReadSeqUpdate update = service.ackReadSeq("u100", "s:u100:u200", 9L);

        assertTrue(update.isChanged());
        assertEquals(9L, update.getReadSeq());
        Mockito.verify(readStateService).acknowledge("u100", "s:u100:u200", 9L);
    }

    @Test
    void getConversationReadSnapshotsShouldComputeUnreadFromMaxAndReadWatermarks() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQueryService = mock(MessageHistoryQueryService.class);
        UserConversation conversation = new UserConversation();
        conversation.setConversationId("s:u100:u200");
        when(conversationService.getConversations("u100", List.of("s:u100:u200")))
                .thenReturn(List.of(conversation));
        when(stateStore.getUserReadSeq("u100", "s:u100:u200")).thenReturn(2L);
        when(stateStore.getConversationPublished("s:u100:u200"))
                .thenReturn(new ConversationStateStore.PublishedProgress(10L, 0L));

        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(
                conversationService,
                mock(UserConversationSyncPointRepository.class), stateStore,
                historyQueryService, mock(ReadStateService.class));

        var snapshots = service.getConversationReadSnapshots("u100", List.of("s:u100:u200"));

        assertEquals(8L, snapshots.get("s:u100:u200").getUnreadCount());
        assertFalse(snapshots.get("s:u100:u200").isUnreadPendingCalibration());
        Mockito.verifyNoInteractions(historyQueryService);
    }

    @Test
    void getConversationReadSnapshotsShouldComputeBatchUnreadWithoutHistoryScan() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQueryService = mock(MessageHistoryQueryService.class);
        UserConversation c1 = new UserConversation();
        c1.setConversationId("s:u100:u200");
        UserConversation c2 = new UserConversation();
        c2.setConversationId("s:u100:u300");
        List<String> convIds = List.of("s:u100:u200", "s:u100:u300");
        when(conversationService.getConversations("u100", convIds)).thenReturn(List.of(c1, c2));
        when(stateStore.getUserReadSeqBatch("u100", convIds))
                .thenReturn(Map.of("s:u100:u200", 2L, "s:u100:u300", 5L));
        when(stateStore.getConversationPublishedBatch(convIds)).thenReturn(Map.of(
                "s:u100:u200", new ConversationStateStore.PublishedProgress(10L, 0L),
                "s:u100:u300", new ConversationStateStore.PublishedProgress(9L, 0L)));

        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(
                conversationService,
                mock(UserConversationSyncPointRepository.class), stateStore,
                historyQueryService, mock(ReadStateService.class));

        var snapshots = service.getConversationReadSnapshots("u100", convIds);

        assertEquals(8L, snapshots.get("s:u100:u200").getUnreadCount());
        assertEquals(4L, snapshots.get("s:u100:u300").getUnreadCount());
        Mockito.verifyNoInteractions(historyQueryService);
    }

    @Test
    void pullMessagesBySeqRangesShouldPreserveBoundedPageCursorAndIncompleteFlagOnSparseGaps() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQueryService = mock(MessageHistoryQueryService.class);
        UserConversation conversation = new UserConversation();
        conversation.setConversationId("s:u100:u200");
        when(conversationService.getConversations("u100", List.of("s:u100:u200")))
                .thenReturn(List.of(conversation));
        when(stateStore.getConversationPublished("s:u100:u200"))
                .thenReturn(new ConversationStateStore.PublishedProgress(100_000L, 0L));
        SeqRangePage page =
                new SeqRangePage();
        page.setMessages(List.of());
        page.setCoveredEndSeq(1600L);
        page.setNextBeginSeq(1601L);
        page.setCompleted(false);
        page.setScannedBlocks(16);
        when(historyQueryService.pullMessagesPageBySeqRange("s:u100:u200", 1L, 100_000L, 200))
                .thenReturn(page);

        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(
                conversationService,
                mock(UserConversationSyncPointRepository.class), stateStore,
                historyQueryService, mock(ReadStateService.class));

        SeqRangeRequest range = new SeqRangeRequest();
        range.setConversationId("s:u100:u200");
        range.setBeginSeq(1L);
        range.setEndSeq(100_000L);
        PullMessages response = service.pullMessagesBySeqRanges("u100", List.of(range), 999);

        assertTrue(response.getMessagesByConversation().get("s:u100:u200").isEmpty());
        assertEquals(1600L, response.getEndSeqByConversation().get("s:u100:u200"));
        assertEquals(Boolean.FALSE, response.getCompletedByConversation().get("s:u100:u200"));
    }

    @Test
    void pullMessagesBySeqRangesShouldThrowRetryableExceptionAndNeverFallbackWhenPageIsNull() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQueryService = mock(MessageHistoryQueryService.class);
        UserConversation conversation = new UserConversation();
        conversation.setConversationId("s:u100:u200");
        when(conversationService.getConversations("u100", List.of("s:u100:u200")))
                .thenReturn(List.of(conversation));
        when(stateStore.getConversationPublished("s:u100:u200"))
                .thenReturn(new ConversationStateStore.PublishedProgress(20L, 0L));
        when(historyQueryService.pullMessagesPageBySeqRange("s:u100:u200", 11L, 15L, 10))
                .thenReturn(null);

        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(
                conversationService,
                mock(UserConversationSyncPointRepository.class), stateStore,
                historyQueryService, mock(ReadStateService.class));

        SeqRangeRequest range = new SeqRangeRequest();
        range.setConversationId("s:u100:u200");
        range.setBeginSeq(11L);
        range.setEndSeq(15L);

        assertThrows(IllegalStateException.class,
                () -> service.pullMessagesBySeqRanges("u100", List.of(range), 10));
        verify(historyQueryService, never()).pullMessagesBySeqRange(anyString(), anyLong(), anyLong(), anyInt());
    }

    @Test
    void pullMessagesBySeqRangesShouldFailRetryablyOnNullBatchAndKeepIncompleteOnMissingEntry() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQueryService = mock(MessageHistoryQueryService.class);
        UserConversation c1 = new UserConversation();
        c1.setConversationId("s:u100:c1");
        UserConversation c2 = new UserConversation();
        c2.setConversationId("s:u100:c2");
        List<String> convIds = List.of("s:u100:c1", "s:u100:c2");
        when(conversationService.getConversations("u100", convIds)).thenReturn(List.of(c1, c2));
        when(stateStore.getConversationPublishedBatch(convIds)).thenReturn(Map.of(
                "s:u100:c1", new ConversationStateStore.PublishedProgress(10L, 0L),
                "s:u100:c2", new ConversationStateStore.PublishedProgress(10L, 0L)));

        SeqRangeRequest r1 = new SeqRangeRequest();
        r1.setConversationId("s:u100:c1");
        r1.setBeginSeq(1L);
        r1.setEndSeq(5L);
        SeqRangeRequest r2 = new SeqRangeRequest();
        r2.setConversationId("s:u100:c2");
        r2.setBeginSeq(3L);
        r2.setEndSeq(8L);

        when(historyQueryService.pullMessagesPagesBatch(anyList(), anyInt(), anyInt(), anyInt()))
                .thenReturn(null);

        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(
                conversationService,
                mock(UserConversationSyncPointRepository.class), stateStore,
                historyQueryService, mock(ReadStateService.class));

        assertThrows(IllegalStateException.class,
                () -> service.pullMessagesBySeqRanges("u100", List.of(r1, r2), 10));

        SeqRangePage p1 = new SeqRangePage();
        p1.setMessages(List.of(message(1L)));
        p1.setCoveredEndSeq(5L);
        p1.setCompleted(true);
        Map<String, SeqRangePage> partial = new LinkedHashMap<>();
        partial.put("s:u100:c1", p1);
        partial.put("s:u100:c2", null);
        when(historyQueryService.pullMessagesPagesBatch(anyList(), anyInt(), anyInt(), anyInt()))
                .thenReturn(partial);

        PullMessages pulled = service.pullMessagesBySeqRanges("u100", List.of(r1, r2), 10);
        assertEquals(5L, pulled.getEndSeqByConversation().get("s:u100:c1"));
        assertTrue(pulled.getCompletedByConversation().get("s:u100:c1"));
        assertTrue(pulled.getMessagesByConversation().get("s:u100:c2").isEmpty());
        assertEquals(2L, pulled.getEndSeqByConversation().get("s:u100:c2"));
        assertFalse(pulled.getCompletedByConversation().get("s:u100:c2"));
    }

    @Test
    void pullMessagesBySeqRangesShouldApplyEquivalentBudgetAcrossSingleAndBatchAndAvoidPerConvAmplification() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQueryService = mock(MessageHistoryQueryService.class);
        UserConversation c1 = new UserConversation();
        c1.setConversationId("s:u100:c1");
        UserConversation c2 = new UserConversation();
        c2.setConversationId("s:u100:c2");
        List<String> convIds = List.of("s:u100:c1", "s:u100:c2");
        when(conversationService.getConversations("u100", List.of("s:u100:c1"))).thenReturn(List.of(c1));
        when(conversationService.getConversations("u100", convIds)).thenReturn(List.of(c1, c2));
        when(stateStore.getConversationPublished("s:u100:c1"))
                .thenReturn(new ConversationStateStore.PublishedProgress(10L, 0L));
        when(stateStore.getConversationPublishedBatch(convIds)).thenReturn(Map.of(
                "s:u100:c1", new ConversationStateStore.PublishedProgress(10L, 0L),
                "s:u100:c2", new ConversationStateStore.PublishedProgress(20L, 0L)));

        // 构造单条 256 + 600 = 856 字节，预算设为 1024（下限），首条放行、第二条截断。
        Message m1 = messageWithSize(1L, 600);
        Message m2 = messageWithSize(2L, 600);
        SeqRangePage singlePage = new SeqRangePage();
        singlePage.setMessages(List.of(m1, m2));
        singlePage.setCoveredEndSeq(10L);
        singlePage.setCompleted(true);
        when(historyQueryService.pullMessagesPageBySeqRange("s:u100:c1", 1L, 10L, 10))
                .thenReturn(singlePage);

        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(
                conversationService,
                stateStore,
                mock(ReadStateService.class),
                ConversationVisibilityResolver.basic(stateStore, mock(UserConversationSyncPointRepository.class)),
                1024
        );
        setHistoryQueryService(service, historyQueryService);

        SeqRangeRequest r1 = range("s:u100:c1", 1L, 10L);
        PullMessages singleResp = service.pullMessagesBySeqRanges("u100", List.of(r1), 10);
        assertEquals(List.of(1L), singleResp.getMessagesByConversation().get("s:u100:c1").stream()
                .map(Message::getSeq).toList());
        assertEquals(1L, singleResp.getEndSeqByConversation().get("s:u100:c1"));
        assertFalse(singleResp.getCompletedByConversation().get("s:u100:c1"));

        SeqRangePage batchP1 = new SeqRangePage();
        batchP1.setMessages(List.of(m1, m2));
        batchP1.setCoveredEndSeq(10L);
        batchP1.setCompleted(true);
        SeqRangePage batchP2 = new SeqRangePage();
        batchP2.setMessages(List.of(messageWithSize(5L, 600)));
        batchP2.setCoveredEndSeq(20L);
        batchP2.setCompleted(true);
        when(historyQueryService.pullMessagesPagesBatch(anyList(), anyInt(), anyInt(), anyInt()))
                .thenReturn(Map.of("s:u100:c1", batchP1, "s:u100:c2", batchP2));

        SeqRangeRequest r2 = range("s:u100:c2", 5L, 20L);
        PullMessages batchResp = service.pullMessagesBySeqRanges("u100", List.of(r1, r2), 10);
        assertEquals(singleResp.getMessagesByConversation().get("s:u100:c1").stream().map(Message::getSeq).toList(),
                batchResp.getMessagesByConversation().get("s:u100:c1").stream().map(Message::getSeq).toList());
        assertEquals(1L, batchResp.getEndSeqByConversation().get("s:u100:c1"));
        assertFalse(batchResp.getCompletedByConversation().get("s:u100:c1"));
        assertTrue(batchResp.getMessagesByConversation().get("s:u100:c2").isEmpty());
        assertEquals(4L, batchResp.getEndSeqByConversation().get("s:u100:c2"));
        assertFalse(batchResp.getCompletedByConversation().get("s:u100:c2"));
        // 多会话只允许一次批量 RPC。
        verify(historyQueryService, Mockito.times(1)).pullMessagesPagesBatch(anyList(), anyInt(), anyInt(), anyInt());
    }

    @Test
    void pullMessagesBySeqRangesShouldLockDuplicateConversationLastWriteWinsSemantics() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQueryService = mock(MessageHistoryQueryService.class);
        UserConversation c1 = new UserConversation();
        c1.setConversationId("s:u100:c1");
        when(conversationService.getConversations("u100", List.of("s:u100:c1", "s:u100:c1")))
                .thenReturn(List.of(c1));
        when(stateStore.getConversationPublished("s:u100:c1"))
                .thenReturn(new ConversationStateStore.PublishedProgress(20L, 0L));

        SeqRangePage page = new SeqRangePage();
        page.setMessages(List.of(messageWithSize(11L, 10)));
        page.setCoveredEndSeq(15L);
        page.setCompleted(true);
        when(historyQueryService.pullMessagesPagesBatch(anyList(), anyInt(), anyInt(), anyInt()))
                .thenReturn(Map.of("s:u100:c1", page));

        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(
                conversationService,
                mock(UserConversationSyncPointRepository.class),
                stateStore,
                historyQueryService,
                mock(ReadStateService.class)
        );
        PullMessages pulled = service.pullMessagesBySeqRanges(
                "u100", List.of(range("s:u100:c1", 1L, 5L), range("s:u100:c1", 11L, 15L)), 10);

        assertEquals(List.of(11L), pulled.getMessagesByConversation().get("s:u100:c1").stream()
                .map(Message::getSeq).toList());
        assertEquals(15L, pulled.getEndSeqByConversation().get("s:u100:c1"));
        assertTrue(pulled.getCompletedByConversation().get("s:u100:c1"));
    }

    @Test
    void offlineSenderReconnectShouldRecoverMaxPeerDeliveredSeqAcrossDevicesAndKeepZeroForGroups() {
        ConversationService conversationService = mock(ConversationService.class);
        UserConversationSyncPointRepository syncPointRepo = mock(UserConversationSyncPointRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQueryService = mock(MessageHistoryQueryService.class);
        DeliveryStateStore deliveryStateStore = mock(DeliveryStateStore.class);

        String singleAb = "s:uA:uB";
        String singleAc = "s:uA:uC";
        String groupConv = "g:crew";

        UserConversation bView = new UserConversation();
        bView.setOwnerUserId("uB");
        bView.setConversationId(singleAb);
        bView.setChatType(ChatType.PRIVATE.getCode());
        bView.setTargetId("uA");
        when(conversationService.getConversation("uB", singleAb)).thenReturn(bView);
        when(stateStore.getConversationPublished(singleAb))
                .thenReturn(new ConversationStateStore.PublishedProgress(20L, 0L));
        when(deliveryStateStore.advanceFromPersisted("uB", singleAb, 15L, 0L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(15L, true, false));
        when(deliveryStateStore.advanceFromPersisted("uB", singleAb, 9L, 0L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(15L, false, true));

        InMemoryDeliveredSyncPointRepository deliveredSyncRepo = new InMemoryDeliveredSyncPointRepository();
        DeliverySeqPersistenceWriter persistenceWriter =
                new DeliverySeqPersistenceWriter(deliveredSyncRepo, 2, 16, false);
        DeliveryStateServiceImpl deliveryStateService = new DeliveryStateServiceImpl(
                deliveryStateStore,
                deliveredSyncRepo,
                persistenceWriter,
                null,
                ConversationVisibilityResolver.basic(stateStore, deliveredSyncRepo));

        // A 发送消息后离线，B 多设备（ios=15, android=9）回执收敛到会话级 delivered_seq=15；另有无关用户 uX 写入同会话干扰项。
        deliveryStateService.acknowledge("uB", "ios-1", singleAb, 15L, "ack-ios");
        deliveryStateService.acknowledge("uB", "android-1", singleAb, 9L, "ack-android");
        persistenceWriter.shutdown();
        deliveredSyncRepo.updateReadSeq("uB", singleAb, 12L);
        deliveredSyncRepo.updateReadSeq("uX", singleAb, 88L);
        deliveredSyncRepo.updateDeliveredSeqBatch(List.of(
                new UserConversationSyncPointRepository.DeliveredSeqUpdate("uX", singleAb, 99L)));

        UserConversation aSingleAb = new UserConversation();
        aSingleAb.setOwnerUserId("uA");
        aSingleAb.setConversationId(singleAb);
        aSingleAb.setUpdatedAt(300L);
        UserConversation aSingleAc = new UserConversation();
        aSingleAc.setOwnerUserId("uA");
        aSingleAc.setConversationId(singleAc);
        aSingleAc.setUpdatedAt(200L);
        UserConversation aGroup = new UserConversation();
        aGroup.setOwnerUserId("uA");
        aGroup.setConversationId(groupConv);
        aGroup.setUpdatedAt(100L);
        List<String> allIds = List.of(singleAb, singleAc, groupConv);

        when(conversationService.getConversations("uA", allIds)).thenReturn(List.of(aSingleAb, aSingleAc, aGroup));
        when(conversationService.getAllConversations("uA")).thenReturn(List.of(aSingleAb, aSingleAc, aGroup));
        when(stateStore.getUserReadSeqBatch("uA", allIds))
                .thenReturn(Map.of(singleAb, 20L, singleAc, 5L, groupConv, 8L));
        when(stateStore.getConversationPublishedBatch(allIds)).thenReturn(Map.of(
                singleAb, new ConversationStateStore.PublishedProgress(20L, 0L),
                singleAc, new ConversationStateStore.PublishedProgress(5L, 0L),
                groupConv, new ConversationStateStore.PublishedProgress(8L, 0L)));

        ConversationSyncServiceImpl syncService = new ConversationSyncServiceImpl(
                conversationService,
                deliveredSyncRepo,
                stateStore,
                historyQueryService,
                mock(ReadStateService.class));

        Map<String, ConversationReadSnapshot> directSnapshots =
                syncService.getConversationReadSnapshots("uA", allIds);
        assertEquals(15L, directSnapshots.get(singleAb).getPeerDeliveredSeq());
        assertEquals(12L, directSnapshots.get(singleAb).getPeerReadSeq());
        assertEquals(0L, directSnapshots.get(singleAc).getPeerDeliveredSeq());
        assertEquals(0L, directSnapshots.get(singleAc).getPeerReadSeq());
        assertEquals(0L, directSnapshots.get(groupConv).getPeerDeliveredSeq());
        assertEquals(0L, directSnapshots.get(groupConv).getPeerReadSeq());
        assertEquals(1, deliveredSyncRepo.batchQueryCalls, "单批次快照仅发起单次聚合查询且不包含群聊");
        assertEquals(2, deliveredSyncRepo.lastQueryCount, "仅查询 2 个单聊对端，不查群聊");

        ConversationReadSnapshotPage paged =
                syncService.getConversationReadSnapshotsPage("uA", allIds, null, 10);
        assertEquals(15L, paged.getSnapshots().get(singleAb).getPeerDeliveredSeq());
        assertEquals(12L, paged.getSnapshots().get(singleAb).getPeerReadSeq());
        assertEquals(0L, paged.getSnapshots().get(singleAc).getPeerDeliveredSeq());
        assertEquals(0L, paged.getSnapshots().get(singleAc).getPeerReadSeq());
        assertEquals(0L, paged.getSnapshots().get(groupConv).getPeerDeliveredSeq());
        assertEquals(0L, paged.getSnapshots().get(groupConv).getPeerReadSeq());
    }

    @Test
    void coldCacheMissingHotUnreadBatchWithMaxSeq11AndReadSeq0ShouldRecountExact11AndWarmCache() {
        ConversationService conversationService = mock(ConversationService.class);
        UserConversationSyncPointRepository syncPointRepo = mock(UserConversationSyncPointRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQueryService = mock(MessageHistoryQueryService.class);

        String c1 = "s:u100:u200";
        String c2 = "s:u100:u300";
        List<String> convIds = List.of(c1, c2);
        UserConversation uc1 = new UserConversation();
        uc1.setOwnerUserId("u100");
        uc1.setConversationId(c1);
        UserConversation uc2 = new UserConversation();
        uc2.setOwnerUserId("u100");
        uc2.setConversationId(c2);
        when(conversationService.getConversations("u100", convIds)).thenReturn(List.of(uc1, uc2));
        when(stateStore.getUserReadSeqBatch("u100", convIds)).thenReturn(Map.of(c1, 0L, c2, 3L));
        when(stateStore.getConversationPublishedBatch(convIds)).thenReturn(Map.of(
                c1, new ConversationStateStore.PublishedProgress(11L, 0L),
                c2, new ConversationStateStore.PublishedProgress(3L, 0L)));
        when(syncPointRepo.findByIds("u100", convIds)).thenReturn(List.of());

        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(
                conversationService,
                syncPointRepo,
                stateStore,
                historyQueryService,
                mock(ReadStateService.class));

        Map<String, ConversationReadSnapshot> snapshots = service.getConversationReadSnapshots("u100", convIds);

        ConversationReadSnapshot snap1 = snapshots.get(c1);
        assertEquals(11L, snap1.getMaxSeq());
        assertEquals(0L, snap1.getReadSeq());
        assertEquals(11L, snap1.getUnreadCount());
        assertFalse(snap1.isUnreadPendingCalibration());
        assertEquals(0L, snapshots.get(c2).getUnreadCount());
        Mockito.verifyNoInteractions(historyQueryService);
    }

    private static final class InMemoryDeliveredSyncPointRepository implements UserConversationSyncPointRepository {
        private final Map<String, Long> deliveredByUserConv = new ConcurrentHashMap<>();
        private final Map<String, Long> readByUserConv = new ConcurrentHashMap<>();
        int batchQueryCalls;
        int lastQueryCount;

        @Override
        public void updateReadSeq(String userId, String conversationId, long readSeq) {
            if (userId != null && conversationId != null) {
                readByUserConv.merge(userId + "\0" + conversationId, readSeq, Math::max);
            }
        }

        @Override
        public long getMaxSeq(String userId, String conversationId) {
            return 0L;
        }

        @Override
        public void updateMaxSeq(String userId, String conversationId, long maxSeq) {
        }

        @Override
        public long getMinSeq(String userId, String conversationId) {
            return 0L;
        }

        @Override
        public void updateMinSeq(String userId, String conversationId, long minSeq) {
        }

        @Override
        public long getDeletedSeq(String userId, String conversationId) {
            return -1L;
        }

        @Override
        public void updateDeletedSeq(String userId, String conversationId, long deletedSeq) {
        }

        @Override
        public long getReadSeq(String userId, String conversationId) {
            return readByUserConv.getOrDefault(userId + "\0" + conversationId, 0L);
        }

        @Override
        public Map<String, Long> getReadSeqMap(String userId, List<String> conversationIds) {
            if (conversationIds == null || conversationIds.isEmpty()) {
                return Map.of();
            }
            Map<String, Long> map = new LinkedHashMap<>();
            for (String cid : conversationIds) {
                map.put(cid, getReadSeq(userId, cid));
            }
            return map;
        }

        @Override
        public java.util.Optional<UserConversationSyncPoint> find(String userId, String conversationId) {
            return java.util.Optional.empty();
        }

        @Override
        public List<UserConversationSyncPoint> findByIds(String userId, List<String> conversationIds) {
            return List.of();
        }

        @Override
        public List<UserConversationSyncPoint> findByKeys(java.util.Collection<UserConversationRepository.ConversationKey> keys) {
            batchQueryCalls++;
            lastQueryCount = keys == null ? 0 : keys.size();
            if (keys == null || keys.isEmpty()) {
                return List.of();
            }
            List<UserConversationSyncPoint> result = new ArrayList<>();
            for (UserConversationRepository.ConversationKey key : keys) {
                if (key == null || key.ownerUserId() == null || key.conversationId() == null) {
                    continue;
                }
                String mapKey = key.ownerUserId() + "\0" + key.conversationId();
                long delivered = deliveredByUserConv.getOrDefault(mapKey, 0L);
                long read = readByUserConv.getOrDefault(mapKey, 0L);
                if (delivered > 0L || read > 0L) {
                    UserConversationSyncPoint sp = new UserConversationSyncPoint();
                    sp.setId(key.ownerUserId() + ":" + key.conversationId());
                    sp.setUserId(key.ownerUserId());
                    sp.setConversationId(key.conversationId());
                    sp.setDeliveredSeq(delivered);
                    sp.setReadSeq(read);
                    result.add(sp);
                }
            }
            return result;
        }

        @Override
        public List<UserConversationSyncPoint> findByUserId(String userId) {
            return List.of();
        }

        @Override
        public long getDeliveredSeq(String userId, String conversationId) {
            return deliveredByUserConv.getOrDefault(userId + "\0" + conversationId, 0L);
        }

        @Override
        public void updateDeliveredSeqBatch(List<DeliveredSeqUpdate> updates) {
            if (updates == null) {
                return;
            }
            for (DeliveredSeqUpdate update : updates) {
                if (update != null) {
                    deliveredByUserConv.merge(
                            update.userId() + "\0" + update.conversationId(),
                            update.deliveredSeq(),
                            Math::max);
                }
            }
        }

        @Override
        public Map<String, Long> getDeliveredSeqMap(java.util.Collection<UserConversationRepository.ConversationKey> keys) {
            batchQueryCalls++;
            lastQueryCount = keys == null ? 0 : keys.size();
            if (keys == null || keys.isEmpty()) {
                return Map.of();
            }
            Map<String, Long> result = new LinkedHashMap<>();
            for (UserConversationRepository.ConversationKey key : keys) {
                if (key == null || key.ownerUserId() == null || key.conversationId() == null) {
                    continue;
                }
                Long seq = deliveredByUserConv.get(key.ownerUserId() + "\0" + key.conversationId());
                if (seq != null && seq > 0L) {
                    result.merge(key.conversationId(), seq, Math::max);
                }
            }
            return result;
        }
    }

    private static SeqRangeRequest range(String conversationId, long beginSeq, long endSeq) {
        SeqRangeRequest req = new SeqRangeRequest();
        req.setConversationId(conversationId);
        req.setBeginSeq(beginSeq);
        req.setEndSeq(endSeq);
        return req;
    }

    private static Message messageWithSize(long seq, int payloadBytes) {
        Message message = message(seq);
        message.setContent(new byte[payloadBytes]);
        return message;
    }

    private static void setHistoryQueryService(
            ConversationSyncServiceImpl target,
            MessageHistoryQueryService historyQueryService) {
        try {
            var field = ConversationSyncServiceImpl.class.getDeclaredField("messageHistoryQueryService");
            field.setAccessible(true);
            field.set(target, historyQueryService);
        } catch (ReflectiveOperationException ex) {
            throw new RuntimeException(ex);
        }
    }

    private static Message message(long seq) {
        Message message = new Message();
        message.setSeq(seq);
        message.setSenderId("u200");
        message.setReceiverId("u100");
        message.setChatType(ChatType.PRIVATE);
        message.setContentType(ContentType.TEXT);
        return message;
    }
}

