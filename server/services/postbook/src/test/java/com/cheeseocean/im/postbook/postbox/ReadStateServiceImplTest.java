package com.cheeseocean.im.postbook.postbox;

import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.GroupMemberEpoch;
import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import com.cheeseocean.im.common.api.dto.conversation.ReadSeqUpdate;
import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.GroupStatusEnum;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class ReadStateServiceImplTest {

    @Test
    @SuppressWarnings("unchecked")
    void acknowledgePrivateHotPathShouldUseAdvanceIfPresentAndSkipReadSeqLookup() {
        ConversationService conversationService = mock(ConversationService.class);
        UserConversationSyncPointRepository syncPointRepository = mock(UserConversationSyncPointRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ReadSeqPersistenceWriter writer = mock(ReadSeqPersistenceWriter.class);
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        when(dispatcher.dispatchBatch(anyList())).thenReturn(List.of(true, true));

        when(stateStore.getConversationPublished("s:u1:u2"))
                .thenReturn(new ConversationStateStore.PublishedProgress(10L, 0L));
        when(stateStore.advanceReadSeqIfPresent("u1", "s:u1:u2", 99L, 10L))
                .thenReturn(new ConversationStateStore.ReadState(10L, 0, true));

        ReadStateServiceImpl service = createService(
                conversationService, syncPointRepository, stateStore, writer, dispatcher, null);

        ReadSeqUpdate result = service.acknowledge("u1", "s:u1:u2", 99L);

        assertTrue(result.isChanged());
        assertEquals(10L, result.getReadSeq());
        verify(stateStore, never()).getUserReadSeq(any(), any());
        verifyNoInteractions(syncPointRepository);
        verify(stateStore, never()).advanceReadSeqOnly(any(), any(), any(Long.class), any(Long.class), any(Long.class));
        verify(writer).enqueue("u1", "s:u1:u2", 10L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void acknowledgePrivateShouldSkipConversationLookupAndDispatchReadBatchWithoutOutboxOrVersionLog() {
        ConversationService conversationService = mock(ConversationService.class);
        UserConversationSyncPointRepository syncPointRepository = mock(UserConversationSyncPointRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ReadSeqPersistenceWriter writer = mock(ReadSeqPersistenceWriter.class);
        ConversationVersionLogRepository versionLogRepository = mock(ConversationVersionLogRepository.class);
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        when(dispatcher.dispatchBatch(anyList())).thenReturn(List.of(true, true));

        when(stateStore.getUserReadSeq("u1", "s:u1:u2")).thenReturn(3L);
        when(stateStore.getConversationPublished("s:u1:u2"))
                .thenReturn(new ConversationStateStore.PublishedProgress(10L, 0L));
        when(stateStore.advanceReadSeqOnly("u1", "s:u1:u2", 99L, 3L, 10L))
                .thenReturn(new ConversationStateStore.ReadState(10L, 0, true));

        ReadStateServiceImpl service = createService(
                conversationService, syncPointRepository, stateStore, writer, dispatcher, null);

        ReadSeqUpdate result = service.acknowledge("u1", "s:u1:u2", 99L);

        assertTrue(result.isChanged());
        assertEquals(10L, result.getReadSeq());
        assertEquals(List.of("u1", "u2"), result.getNotifyUserIds());
        verify(conversationService, never()).getConversation(any(), any());
        verify(stateStore).advanceReadSeqOnly("u1", "s:u1:u2", 99L, 3L, 10L);
        verify(writer).enqueue("u1", "s:u1:u2", 10L);
        verifyNoInteractions(versionLogRepository);

        ArgumentCaptor<List<ControlNotificationReq>> captor = ArgumentCaptor.forClass(List.class);
        verify(dispatcher).dispatchBatch(captor.capture());
        List<ControlNotificationReq> reqs = captor.getValue();
        assertEquals(2, reqs.size());
        assertEquals("read:u1:s:u1:u2:10:u1", reqs.get(0).getDeliveryId());
        assertEquals("read:u1:s:u1:u2:10:u2", reqs.get(1).getDeliveryId());
        assertEquals(CommandType.CHAT_READ, reqs.get(0).getEnvelope().getCommand());
    }

    @Test
    void acknowledgePrivateShouldRejectForgedOrNonCanonicalIdWithZeroCalls() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ReadSeqPersistenceWriter writer = mock(ReadSeqPersistenceWriter.class);
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        ReadStateServiceImpl service = createService(
                conversationService, mock(UserConversationSyncPointRepository.class),
                stateStore, writer, dispatcher, null);

        assertNull(service.acknowledge("u3", "s:u1:u2", 1L));
        assertNull(service.acknowledge("u1", "s:u2:u1", 1L));
        verifyNoInteractions(conversationService, stateStore, writer, dispatcher);
    }

    @Test
    void acknowledgeShouldKeepExistingCursorWhenRequestDoesNotAdvance() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ReadSeqPersistenceWriter writer = mock(ReadSeqPersistenceWriter.class);
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        when(stateStore.getUserReadSeq("u1", "g:crew")).thenReturn(7L);
        when(stateStore.getConversationPublished("g:crew"))
                .thenReturn(new ConversationStateStore.PublishedProgress(10L, 1L));
        when(stateStore.advanceReadSeqOnly("u1", "g:crew", 6L, 7L, 10L))
                .thenReturn(new ConversationStateStore.ReadState(7L, 3, false));
        ReadStateServiceImpl service = createService(
                conversationService, mock(UserConversationSyncPointRepository.class),
                stateStore, writer, dispatcher, null);

        ReadSeqUpdate result = service.acknowledge("u1", "g:crew", 6L);

        assertFalse(result.isChanged());
        assertEquals(7L, result.getReadSeq());
        assertTrue(result.getNotifyUserIds().isEmpty());
        verify(stateStore).advanceReadSeqOnly("u1", "g:crew", 6L, 7L, 10L);
        verify(writer).enqueue("u1", "g:crew", 7L, false);
        verifyNoInteractions(dispatcher);
    }

    @Test
    void acknowledgeShouldUseAtomicStoreResultWhenConcurrentMessageAdvancesMaxSeq() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ReadSeqPersistenceWriter writer = mock(ReadSeqPersistenceWriter.class);
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        when(dispatcher.dispatchBatch(anyList())).thenReturn(List.of(true));
        when(stateStore.getUserReadSeq("u1", "g:crew")).thenReturn(3L);
        when(stateStore.getConversationPublished("g:crew"))
                .thenReturn(new ConversationStateStore.PublishedProgress(10L, 1L));
        when(stateStore.advanceReadSeqOnly("u1", "g:crew", 10L, 3L, 10L))
                .thenReturn(new ConversationStateStore.ReadState(10L, 1, true));
        ReadStateServiceImpl service = createService(
                conversationService, mock(UserConversationSyncPointRepository.class),
                stateStore, writer, dispatcher, null);

        ReadSeqUpdate result = service.acknowledge("u1", "g:crew", 10L);

        assertEquals(10L, result.getReadSeq());
        assertTrue(result.isChanged());
        verify(writer).enqueue("u1", "g:crew", 10L, false);
        verify(dispatcher).dispatchBatch(anyList());
    }

    @Test
    void partialReadShouldAdvanceReadSeqOnlyWithoutHistoryUnreadScan() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ReadSeqPersistenceWriter writer = mock(ReadSeqPersistenceWriter.class);
        MessageHistoryQueryService historyQueryService = mock(MessageHistoryQueryService.class);
        when(stateStore.getUserReadSeq("u1", "s:u1:u2")).thenReturn(2L);
        when(stateStore.getConversationPublished("s:u1:u2"))
                .thenReturn(new ConversationStateStore.PublishedProgress(10L, 0L));
        when(stateStore.advanceReadSeqOnly("u1", "s:u1:u2", 6L, 2L, 10L))
                .thenReturn(new ConversationStateStore.ReadState(6L, 4, true));

        ReadStateServiceImpl service = createService(
                conversationService, mock(UserConversationSyncPointRepository.class),
                stateStore, writer, null, historyQueryService);

        ReadSeqUpdate result = service.acknowledge("u1", "s:u1:u2", 6L);

        assertTrue(result.isChanged());
        assertEquals(6L, result.getReadSeq());
        verify(conversationService, never()).getConversation(any(), any());
        verify(stateStore).advanceReadSeqOnly("u1", "s:u1:u2", 6L, 2L, 10L);
        verify(writer).enqueue("u1", "s:u1:u2", 6L, false);
        verifyNoInteractions(historyQueryService);
    }

    @Test
    void onlineDispatchFailureShouldNotFailAcknowledge() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ReadSeqPersistenceWriter writer = mock(ReadSeqPersistenceWriter.class);
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        when(dispatcher.dispatchBatch(anyList())).thenThrow(new IllegalStateException("gateway down"));
        when(stateStore.getConversationPublished("s:u1:u2"))
                .thenReturn(new ConversationStateStore.PublishedProgress(10L, 0L));
        when(stateStore.getUserReadSeq("u1", "s:u1:u2")).thenReturn(3L);
        when(stateStore.advanceReadSeqOnly("u1", "s:u1:u2", 10L, 3L, 10L))
                .thenReturn(new ConversationStateStore.ReadState(10L, 0, true));

        ReadStateServiceImpl service = createService(
                conversationService, mock(UserConversationSyncPointRepository.class),
                stateStore, writer, dispatcher, null);

        ReadSeqUpdate result = service.acknowledge("u1", "s:u1:u2", 10L);
        assertTrue(result.isChanged());
        assertEquals(10L, result.getReadSeq());
        verify(conversationService, never()).getConversation(any(), any());
        verify(writer).enqueue("u1", "s:u1:u2", 10L);
        verify(dispatcher).dispatchBatch(anyList());
    }

    @Test
    void departedMemberWithClosedEpochShouldBeRejectedEvenWhenRedisIsWarm() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ReadSeqPersistenceWriter writer = mock(ReadSeqPersistenceWriter.class);
        GroupRepository groupRepository = mock(GroupRepository.class);
        GroupMemberRepository groupMemberRepository = mock(GroupMemberRepository.class);
        GroupMemberEpochRepository epochRepository = mock(GroupMemberEpochRepository.class);

        Group group = new Group();
        group.setGroupId("crew");
        group.setStatus(GroupStatusEnum.NORMAL);
        group.setGroupType(GroupTypeEnum.NORMAL_GROUP);
        when(groupRepository.findById("crew")).thenReturn(Optional.of(group));

        GroupMemberEpoch closedEpoch = new GroupMemberEpoch();
        closedEpoch.setGroupId("crew");
        closedEpoch.setUserId("u1");
        closedEpoch.setJoinedVersion(1L);
        closedEpoch.setLeftVersionExclusive(2L);
        when(epochRepository.findForUser("u1", List.of("crew"))).thenReturn(List.of(closedEpoch));
        when(stateStore.getConversationPublished("g:crew"))
                .thenReturn(new ConversationStateStore.PublishedProgress(10L, 1L));

        ConversationVisibilityResolver resolver = new ConversationVisibilityResolver(
                stateStore, mock(UserConversationSyncPointRepository.class),
                groupRepository, groupMemberRepository, epochRepository);
        ReadStateServiceImpl service = new ReadStateServiceImpl(
                conversationService, stateStore, writer, null, resolver, null);

        assertNull(service.acknowledge("u1", "g:crew", 10L));
        verify(conversationService, never()).getConversation(any(), any());
        verify(stateStore, never()).advanceReadSeqOnly(any(), any(), any(Long.class), any(Long.class), any(Long.class));
        verify(writer, never()).enqueue(any(), any(), any(Long.class));
    }

    @Test
    void groupHotReadShouldSkipConversationDetailAndAdvanceReadSeqOnly() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ReadSeqPersistenceWriter writer = mock(ReadSeqPersistenceWriter.class);
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        when(dispatcher.dispatchBatch(anyList())).thenReturn(List.of(true));
        when(stateStore.getConversationPublished("g:crew"))
                .thenReturn(new ConversationStateStore.PublishedProgress(10L, 1L));
        when(stateStore.getUserReadSeq("u1", "g:crew")).thenReturn(3L);
        when(stateStore.advanceReadSeqOnly("u1", "g:crew", 10L, 3L, 10L))
                .thenReturn(new ConversationStateStore.ReadState(10L, 0, true));

        ReadStateServiceImpl service = createService(
                conversationService, mock(UserConversationSyncPointRepository.class),
                stateStore, writer, dispatcher, null);

        ReadSeqUpdate result = service.acknowledge("u1", "g:crew", 10L);

        assertTrue(result.isChanged());
        assertEquals(10L, result.getReadSeq());
        assertEquals(List.of("u1"), result.getNotifyUserIds());
        verify(conversationService, never()).getConversation(any(), any());
        verify(stateStore).advanceReadSeqOnly("u1", "g:crew", 10L, 3L, 10L);
        verify(writer).enqueue("u1", "g:crew", 10L);
        verify(dispatcher).dispatchBatch(anyList());
    }

    @Test
    void groupHotReadIfPresentShouldSkipReadSeqAndSyncPointQueries() {
        ConversationService conversationService = mock(ConversationService.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ReadSeqPersistenceWriter writer = mock(ReadSeqPersistenceWriter.class);
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        when(dispatcher.dispatchBatch(anyList())).thenReturn(List.of(true));
        when(stateStore.getConversationPublished("g:crew"))
                .thenReturn(new ConversationStateStore.PublishedProgress(10L, 1L));
        when(stateStore.advanceReadSeqIfPresent("u1", "g:crew", 10L, 10L))
                .thenReturn(new ConversationStateStore.ReadState(10L, 0, true));

        ReadStateServiceImpl service = createService(
                conversationService, syncPoints, stateStore, writer, dispatcher, null);

        ReadSeqUpdate result = service.acknowledge("u1", "g:crew", 10L);

        assertTrue(result.isChanged());
        assertEquals(10L, result.getReadSeq());
        verify(stateStore, never()).getUserReadSeq(any(), any());
        verifyNoInteractions(syncPoints);
        verify(stateStore, never()).advanceReadSeqOnly(any(), any(), any(Long.class), any(Long.class), any(Long.class));
        verify(writer).enqueue("u1", "g:crew", 10L);
    }

    @Test
    void nonStandardPrefixConversationShouldStillCheckVisibilityViaConversationService() {
        ConversationService conversationService = mock(ConversationService.class);
        UserConversation conversation = new UserConversation();
        conversation.setConversationId("n:u1");
        conversation.setChatType(ChatType.NOTIFICATION.getCode());
        when(conversationService.getConversation("u1", "n:u1")).thenReturn(null);

        ReadStateServiceImpl service = createService(
                conversationService, mock(UserConversationSyncPointRepository.class),
                mock(ConversationStateStore.class), mock(ReadSeqPersistenceWriter.class),
                null, null);

        assertNull(service.acknowledge("u1", "n:u1", 5L));
        verify(conversationService).getConversation("u1", "n:u1");
    }

    private static ReadStateServiceImpl createService(
            ConversationService conversationService,
            UserConversationSyncPointRepository syncPointRepository,
            ConversationStateStore stateStore,
            ReadSeqPersistenceWriter writer,
            ControlNotificationDispatcher dispatcher,
            MessageHistoryQueryService historyQueryService) {
        ReadStateAsyncEventWriter eventWriter = ReadStateAsyncEventWriter.directForTest(dispatcher);
        return new ReadStateServiceImpl(
                conversationService,
                stateStore,
                writer,
                eventWriter,
                resolverWithActiveGroup(stateStore, syncPointRepository),
                historyQueryService);
    }

    private static ConversationVisibilityResolver resolverWithActiveGroup(
            ConversationStateStore stateStore, UserConversationSyncPointRepository syncPoints) {
        GroupRepository groups = mock(GroupRepository.class);
        Group group = new Group();
        group.setGroupId("crew");
        group.setStatus(GroupStatusEnum.NORMAL);
        group.setGroupType(GroupTypeEnum.NORMAL_GROUP);
        when(groups.findById("crew")).thenReturn(Optional.of(group));
        GroupMemberEpochRepository epochs = mock(GroupMemberEpochRepository.class);
        GroupMemberEpoch epoch = new GroupMemberEpoch();
        epoch.setGroupId("crew");
        epoch.setUserId("u1");
        epoch.setJoinedVersion(1L);
        epoch.setLeftVersionExclusive(Long.MAX_VALUE);
        when(epochs.findForUser("u1", List.of("crew"))).thenReturn(List.of(epoch));
        return new ConversationVisibilityResolver(stateStore, syncPoints, groups, mock(GroupMemberRepository.class), epochs);
    }
}
