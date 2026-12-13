package com.cheeseocean.im.business.service.conversation;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.dto.conversation.PullMessages;
import com.cheeseocean.im.common.api.dto.conversation.ReadSeqUpdate;
import com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.core.business.repository.ConversationSequenceRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class ConversationSyncServiceImplTest {

    @Test
    void getConversationMaxSeqsShouldPreferUserHotState() {
        ConversationService                 conversationService = mock(ConversationService.class);
        ConversationSequenceRepository      rangeRepository     = mock(ConversationSequenceRepository.class);
        UserConversationSyncPointRepository syncPointRepository = mock(UserConversationSyncPointRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQueryService = mock(MessageHistoryQueryService.class);
        ReadStateService readStateService = mock(ReadStateService.class);

        when(conversationService.getConversationIds("u100")).thenReturn(List.of("s:u100:u200"));
        UserConversation conversation = new UserConversation();
        conversation.setConversationId("s:u100:u200");
        when(conversationService.getConversations("u100", List.of("s:u100:u200")))
                .thenReturn(List.of(conversation));
        when(stateStore.getUserMaxSeq("u100", "s:u100:u200")).thenReturn(12L);

        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(
                conversationService,
                rangeRepository,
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
        ConversationSequenceRepository      rangeRepository     = mock(ConversationSequenceRepository.class);
        UserConversationSyncPointRepository syncPointRepository = mock(UserConversationSyncPointRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQueryService = mock(MessageHistoryQueryService.class);
        ReadStateService readStateService = mock(ReadStateService.class);

        when(conversationService.getConversationIds("u100")).thenReturn(null);

        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(
                conversationService,
                rangeRepository,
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
        ConversationSequenceRepository      rangeRepository     = mock(ConversationSequenceRepository.class);
        UserConversationSyncPointRepository syncPointRepository = mock(UserConversationSyncPointRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQueryService = mock(MessageHistoryQueryService.class);
        ReadStateService readStateService = mock(ReadStateService.class);

        UserConversation conversation = new UserConversation();
        conversation.setOwnerUserId("u100");
        conversation.setConversationId("s:u100:u200");
        when(conversationService.getConversations("u100", List.of("s:u100:u200"))).thenReturn(List.of(conversation));
        when(stateStore.getUserMaxSeq("u100", "s:u100:u200")).thenReturn(20L);
        when(historyQueryService.pullMessagesBySeqRange("s:u100:u200", 11L, 15L, 10))
                .thenReturn(List.of(message(11L), message(12L)));

        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(
                conversationService,
                rangeRepository,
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
    void pullMessagesBySeqRangesShouldTreatNullVisibleConversationsAsEmpty() {
        ConversationService                 conversationService = mock(ConversationService.class);
        ConversationSequenceRepository      rangeRepository     = mock(ConversationSequenceRepository.class);
        UserConversationSyncPointRepository syncPointRepository = mock(UserConversationSyncPointRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQueryService = mock(MessageHistoryQueryService.class);
        ReadStateService readStateService = mock(ReadStateService.class);

        when(conversationService.getConversations("u100", List.of("s:u100:u200"))).thenReturn(null);

        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(
                conversationService,
                rangeRepository,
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
                mock(ConversationSequenceRepository.class),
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
        org.mockito.Mockito.verifyNoInteractions(historyQueryService);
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
        when(history.pullMessagesBySeqRange(conversationId, 1L, 10L, 10)).thenReturn(List.of());
        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(conversations,
                mock(ConversationSequenceRepository.class), mock(UserConversationSyncPointRepository.class), hot,
                history, mock(ReadStateService.class));
        SeqRangeRequest range = new SeqRangeRequest();
        range.setConversationId(conversationId);
        range.setBeginSeq(1L);
        range.setEndSeq(10L);

        service.pullMessagesBySeqRanges("u100", List.of(range), 10);

        org.mockito.Mockito.verify(history).pullMessagesBySeqRange(conversationId, 1L, 10L, 10);
    }

    @Test
    void ackReadSeqShouldDelegateToReadStateService() {
        ConversationService                 conversationService = mock(ConversationService.class);
        ConversationSequenceRepository      rangeRepository     = mock(ConversationSequenceRepository.class);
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
                rangeRepository,
                syncPointRepository,
                stateStore,
                historyQueryService,
                readStateService
        );

        ReadSeqUpdate update = service.ackReadSeq("u100", "s:u100:u200", 9L);

        assertTrue(update.isChanged());
        assertEquals(9L, update.getReadSeq());
        org.mockito.Mockito.verify(readStateService).acknowledge("u100", "s:u100:u200", 9L);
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
                conversationService, mock(ConversationSequenceRepository.class),
                mock(UserConversationSyncPointRepository.class), stateStore,
                historyQueryService, mock(ReadStateService.class));

        var snapshots = service.getConversationReadSnapshots("u100", List.of("s:u100:u200"));

        assertEquals(3L, snapshots.get("s:u100:u200").getUnreadCount());
        org.mockito.Mockito.verify(stateStore).warmUnreadState("u100", "s:u100:u200", 10L, 2L, 3);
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
                conversationService, mock(ConversationSequenceRepository.class),
                mock(UserConversationSyncPointRepository.class), stateStore,
                historyQueryService, mock(ReadStateService.class));

        var snapshots = service.getConversationReadSnapshots("u100", List.of("s:u100:u200"));

        assertEquals(0L, snapshots.get("s:u100:u200").getUnreadCount());
        org.mockito.Mockito.verifyNoInteractions(historyQueryService);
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
        when(historyQueryService.countUnreadMessagesBatch(org.mockito.ArgumentMatchers.eq("u100"),
                org.mockito.ArgumentMatchers.anyList()))
                .thenReturn(Map.of("s:u100:u200", 4L, "s:u100:u300", 2L));

        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(
                conversationService, mock(ConversationSequenceRepository.class),
                mock(UserConversationSyncPointRepository.class), stateStore,
                historyQueryService, mock(ReadStateService.class));

        var snapshots = service.getConversationReadSnapshots("u100", convIds);

        assertEquals(4L, snapshots.get("s:u100:u200").getUnreadCount());
        assertEquals(2L, snapshots.get("s:u100:u300").getUnreadCount());
        org.mockito.Mockito.verify(historyQueryService, org.mockito.Mockito.times(1))
                .countUnreadMessagesBatch(org.mockito.ArgumentMatchers.eq("u100"),
                        org.mockito.ArgumentMatchers.argThat(list -> list.size() == 2));
        org.mockito.Mockito.verify(historyQueryService, org.mockito.Mockito.never())
                .countUnreadMessages(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong());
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
        com.cheeseocean.im.common.api.dto.message.SeqRangePage page =
                new com.cheeseocean.im.common.api.dto.message.SeqRangePage();
        page.setMessages(List.of());
        page.setCoveredEndSeq(1600L);
        page.setNextBeginSeq(1601L);
        page.setCompleted(false);
        page.setScannedBlocks(16);
        when(historyQueryService.pullMessagesPageBySeqRange("s:u100:u200", 1L, 100_000L, 200))
                .thenReturn(page);

        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(
                conversationService, mock(ConversationSequenceRepository.class),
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

