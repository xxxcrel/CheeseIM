package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.dto.conversation.PullMessages;
import com.cheeseocean.im.common.api.dto.conversation.ReadSeqUpdate;
import com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SeqRangePage;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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
        when(stateStore.getUserMaxSeq("u100", "s:u100:u200")).thenReturn(12L);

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
        when(stateStore.getUserMaxSeq("u100", "s:u100:u200")).thenReturn(20L);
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
        when(stateStore.getUserMaxSeq("u100", conversationId)).thenReturn(null);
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
        when(hot.getUserMaxSeq("u100", conversationId)).thenReturn(10L);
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
    void getConversationReadSnapshotsShouldRecoverExactUnreadFromHistoryInsteadOfMaxMinusRead() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQueryService = mock(MessageHistoryQueryService.class);
        UserConversation conversation = new UserConversation();
        conversation.setConversationId("s:u100:u200");
        when(conversationService.getConversations("u100", List.of("s:u100:u200")))
                .thenReturn(List.of(conversation));
        when(stateStore.getUserReadSeq("u100", "s:u100:u200")).thenReturn(2L);
        when(stateStore.getUserMaxSeq("u100", "s:u100:u200")).thenReturn(10L);
        when(stateStore.getUnreadOrNull("u100", "s:u100:u200")).thenReturn(null);
        when(historyQueryService.countUnreadMessages("s:u100:u200", "u100", 2L, 10L)).thenReturn(3L);

        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(
                conversationService,
                mock(UserConversationSyncPointRepository.class), stateStore,
                historyQueryService, mock(ReadStateService.class));

        var snapshots = service.getConversationReadSnapshots("u100", List.of("s:u100:u200"));

        assertEquals(3L, snapshots.get("s:u100:u200").getUnreadCount());
        Mockito.verify(stateStore).warmUnreadState("u100", "s:u100:u200", 10L, 2L, 3);
    }

    @Test
    void getConversationReadSnapshotsShouldRespectCachedZeroUnreadEvenWhenMaxExceedsRead() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQueryService = mock(MessageHistoryQueryService.class);
        UserConversation conversation = new UserConversation();
        conversation.setConversationId("s:u100:u200");
        when(conversationService.getConversations("u100", List.of("s:u100:u200")))
                .thenReturn(List.of(conversation));
        when(stateStore.getUserReadSeq("u100", "s:u100:u200")).thenReturn(2L);
        when(stateStore.getUserMaxSeq("u100", "s:u100:u200")).thenReturn(10L);
        when(stateStore.getUnreadOrNull("u100", "s:u100:u200")).thenReturn(0);

        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(
                conversationService,
                mock(UserConversationSyncPointRepository.class), stateStore,
                historyQueryService, mock(ReadStateService.class));

        var snapshots = service.getConversationReadSnapshots("u100", List.of("s:u100:u200"));

        assertEquals(0L, snapshots.get("s:u100:u200").getUnreadCount());
        Mockito.verifyNoInteractions(historyQueryService);
    }

    @Test
    void getConversationReadSnapshotsShouldBatchColdUnreadRecountsIntoSingleRpc() {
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
        when(stateStore.getUserMaxSeqBatch("u100", convIds))
                .thenReturn(Map.of("s:u100:u200", 10L, "s:u100:u300", 9L));
        when(stateStore.getUnreadOrNullBatch("u100", convIds)).thenReturn(Map.of());
        when(historyQueryService.countUnreadMessagesBatch(ArgumentMatchers.eq("u100"),
                ArgumentMatchers.anyList()))
                .thenReturn(Map.of("s:u100:u200", 4L, "s:u100:u300", 2L));

        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(
                conversationService,
                mock(UserConversationSyncPointRepository.class), stateStore,
                historyQueryService, mock(ReadStateService.class));

        var snapshots = service.getConversationReadSnapshots("u100", convIds);

        assertEquals(4L, snapshots.get("s:u100:u200").getUnreadCount());
        assertEquals(2L, snapshots.get("s:u100:u300").getUnreadCount());
        Mockito.verify(historyQueryService, Mockito.times(1))
                .countUnreadMessagesBatch(ArgumentMatchers.eq("u100"),
                        ArgumentMatchers.argThat(list -> list.size() == 2));
        Mockito.verify(historyQueryService, Mockito.never())
                .countUnreadMessages(ArgumentMatchers.anyString(), ArgumentMatchers.anyString(),
                        ArgumentMatchers.anyLong(), ArgumentMatchers.anyLong());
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
        when(stateStore.getUserMaxSeq("u100", "s:u100:u200")).thenReturn(100_000L);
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
        when(stateStore.getUserMaxSeq("u100", "s:u100:u200")).thenReturn(20L);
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
        when(stateStore.getUserMaxSeqBatch("u100", convIds)).thenReturn(Map.of("s:u100:c1", 10L, "s:u100:c2", 10L));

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
        when(stateStore.getUserMaxSeq("u100", "s:u100:c1")).thenReturn(10L);
        when(stateStore.getUserMaxSeqBatch("u100", convIds)).thenReturn(Map.of("s:u100:c1", 10L, "s:u100:c2", 20L));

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
        when(stateStore.getUserMaxSeq("u100", "s:u100:c1")).thenReturn(20L);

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

