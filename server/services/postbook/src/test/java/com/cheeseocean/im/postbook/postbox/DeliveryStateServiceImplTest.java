package com.cheeseocean.im.postbook.postbox;

import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import com.cheeseocean.im.common.api.dto.conversation.DeliverySeqUpdate;
import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.store.delivery.DeliveryStateStore;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class DeliveryStateServiceImplTest {

    @Test
    void shouldClampToVisibleMaxAndPersistOnlyActualConversationHighWatermark() {
        ConversationService conversations = mock(ConversationService.class);
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        DeliverySeqPersistenceWriter writer = mock(DeliverySeqPersistenceWriter.class);
        when(conversationState.getConversationPublished("s:u1:u2"))
                .thenReturn(new ConversationStateStore.PublishedProgress(12L, 0L));
        when(deliveryState.advanceIfPresent("u2", "s:u1:u2", 12L))
                .thenReturn(null);
        when(deliveryState.advanceFromPersisted("u2", "s:u1:u2", 12L, 0L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(12L, true, false));
        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                deliveryState, syncPoints, writer, null,
                ConversationVisibilityResolver.basic(conversationState, syncPoints));

        DeliverySeqUpdate result = service.acknowledge("u2", "ios-1", "s:u1:u2", 99L, "op-1");

        assertEquals(12L, result.getDeliveredSeq());
        verify(writer).enqueue("u2", "s:u1:u2", 12L);
        verifyNoInteractions(conversations);
    }

    @Test
    void shouldFallbackToPersistedUserMaxWhenRedisHotStateIsMissing() {
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        when(syncPoints.getMaxSeq("u2", "s:u1:u2")).thenReturn(7L);
        when(conversationState.getConversationPublished("s:u1:u2"))
                .thenReturn(new ConversationStateStore.PublishedProgress(7L, 0L));
        when(deliveryState.advanceFromPersisted("u2", "s:u1:u2", 7L, 0L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(7L, true, false));
        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                deliveryState, syncPoints, mock(DeliverySeqPersistenceWriter.class), null,
                ConversationVisibilityResolver.basic(conversationState, syncPoints));

        DeliverySeqUpdate result = service.acknowledge("u2", "ios-1", "s:u1:u2", 99L, "op-2");

        assertEquals(7L, result.getDeliveredSeq());
        verify(deliveryState).advanceFromPersisted("u2", "s:u1:u2", 7L, 0L);
    }

    @Test
    void unchangedSameWatermarkRetryShouldRepairPersistenceAndDispatchOnlineWithoutControlOutbox() {
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        DeliverySeqPersistenceWriter writer = mock(DeliverySeqPersistenceWriter.class);
        ControlNotificationDispatcher onlineDispatcher = mock(ControlNotificationDispatcher.class);
        when(onlineDispatcher.dispatch(any(ControlNotificationReq.class))).thenReturn(true);

        when(conversationState.getConversationPublished("s:u1:u2"))
                .thenReturn(new ConversationStateStore.PublishedProgress(12L, 0L));
        when(syncPoints.getDeliveredSeq("u2", "s:u1:u2")).thenReturn(12L);
        when(deliveryState.advanceFromPersisted("u2", "s:u1:u2", 12L, 12L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(12L, false, false));

        DeliveryNotificationBatchDispatcher batchDispatcher =
                new DeliveryNotificationBatchDispatcher(1, 16, false);
        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                deliveryState, syncPoints, writer, batchDispatcher,
                ConversationVisibilityResolver.basic(conversationState, syncPoints),
                null, onlineDispatcher);

        long before = System.currentTimeMillis();
        DeliverySeqUpdate result = service.acknowledge("u2", "ios-1", "s:u1:u2", 12L, "op-retry");
        verifyNoInteractions(onlineDispatcher);
        batchDispatcher.shutdown();
        long after = System.currentTimeMillis();

        assertFalse(result.isChanged());
        verify(writer).enqueue("u2", "s:u1:u2", 12L);

        ArgumentCaptor<ControlNotificationReq> captor = ArgumentCaptor.forClass(ControlNotificationReq.class);
        verify(onlineDispatcher, times(1)).dispatch(captor.capture());
        verify(onlineDispatcher, never()).dispatchBatch(anyList());
        ControlNotificationReq req = captor.getValue();
        assertEquals("u1", req.getUserId());
        assertEquals("delivery:u2:ios-1:s:u1:u2:12", req.getDeliveryId());
        assertEquals(CommandType.CHAT_DELIVERY, req.getEnvelope().getCommand());
        assertEquals("delivery:u2:ios-1:s:u1:u2:12", req.getEnvelope().getRequestId());
        Map<?, ?> body = assertInstanceOf(Map.class, req.getEnvelope().getBody());
        assertEquals("s:u1:u2", body.get("conversationId"));
        assertEquals("u2", body.get("recipientId"));
        assertEquals("ios-1", body.get("deviceId"));
        assertEquals(12L, body.get("deliveredSeq"));
        long updatedAt = (Long) body.get("updatedAt");
        assertTrue(updatedAt >= before && updatedAt <= after);
    }

    @Test
    void multipleAcksInMicroBatchShouldCoalescePerDeviceConversationToHighestDeliveredSeqAndBatchDispatch() {
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        DeliverySeqPersistenceWriter writer = mock(DeliverySeqPersistenceWriter.class);
        ControlNotificationDispatcher onlineDispatcher = mock(ControlNotificationDispatcher.class);
        when(onlineDispatcher.dispatchBatch(anyList())).thenReturn(List.of(Boolean.TRUE, Boolean.TRUE));

        when(conversationState.getConversationPublished("s:u1:u2"))
                .thenReturn(new ConversationStateStore.PublishedProgress(20L, 0L));
        when(conversationState.getConversationPublished("s:u1:u3"))
                .thenReturn(new ConversationStateStore.PublishedProgress(10L, 0L));

        when(deliveryState.advanceFromPersisted("u2", "s:u1:u2", 10L, 0L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(10L, true, false));
        when(deliveryState.advanceFromPersisted("u2", "s:u1:u2", 18L, 0L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(18L, true, false));
        when(deliveryState.advanceFromPersisted("u2", "s:u1:u2", 15L, 0L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(18L, false, true));
        when(deliveryState.advanceFromPersisted("u3", "s:u1:u3", 8L, 0L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(8L, true, false));

        DeliveryNotificationBatchDispatcher batchDispatcher =
                new DeliveryNotificationBatchDispatcher(1, 32, false);
        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                deliveryState, syncPoints, writer, batchDispatcher,
                ConversationVisibilityResolver.basic(conversationState, syncPoints),
                null, onlineDispatcher);

        assertEquals(10L, service.acknowledge("u2", "ios-1", "s:u1:u2", 10L, "op-10").getDeliveredSeq());
        assertEquals(18L, service.acknowledge("u2", "ios-1", "s:u1:u2", 18L, "op-18").getDeliveredSeq());
        DeliverySeqUpdate stale = service.acknowledge("u2", "ios-1", "s:u1:u2", 15L, "op-15");
        assertFalse(stale.isChanged());
        assertEquals(18L, stale.getDeliveredSeq());
        assertEquals(8L, service.acknowledge("u3", "android-1", "s:u1:u3", 8L, "op-8").getDeliveredSeq());

        verifyNoInteractions(onlineDispatcher);
        batchDispatcher.shutdown();

        verify(writer, times(1)).enqueue("u2", "s:u1:u2", 10L);
        verify(writer, times(1)).enqueue("u2", "s:u1:u2", 18L);
        verify(writer, never()).enqueue("u2", "s:u1:u2", 15L);
        verify(writer, times(1)).enqueue("u3", "s:u1:u3", 8L);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ControlNotificationReq>> batchCaptor = ArgumentCaptor.forClass(List.class);
        verify(onlineDispatcher, times(1)).dispatchBatch(batchCaptor.capture());
        verify(onlineDispatcher, never()).dispatch(any());

        List<ControlNotificationReq> sent = batchCaptor.getValue();
        assertEquals(2, sent.size());
        assertEquals("delivery:u2:ios-1:s:u1:u2:18", sent.get(0).getDeliveryId());
        assertEquals(18L, ((Map<?, ?>) sent.get(0).getEnvelope().getBody()).get("deliveredSeq"));
        assertEquals("delivery:u3:android-1:s:u1:u3:8", sent.get(1).getDeliveryId());
        assertEquals(8L, ((Map<?, ?>) sent.get(1).getEnvelope().getBody()).get("deliveredSeq"));
    }

    @Test
    void offlineSenderOrDispatchExceptionShouldSwallowWithoutRetryingOrWritingOutbox() {
        ControlNotificationDispatcher failingDispatcher = mock(ControlNotificationDispatcher.class);
        when(failingDispatcher.dispatch(any())).thenThrow(new IllegalStateException("gateway unreachable"));

        DeliveryNotificationBatchDispatcher batchDispatcher =
                new DeliveryNotificationBatchDispatcher(1, 16, false);
        batchDispatcher.enqueue("s:u1:u2", "u2", "ios-1", "u1", 15L, System.currentTimeMillis(), failingDispatcher);

        assertDoesNotThrow(batchDispatcher::shutdown);
        verify(failingDispatcher, times(1)).dispatch(any());
    }

    @Test
    void privateHotAdvanceIfPresentShouldSkipSyncPointDeliveredLookup() {
        ConversationService conversations = mock(ConversationService.class);
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        DeliverySeqPersistenceWriter writer = mock(DeliverySeqPersistenceWriter.class);

        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                deliveryState,
                syncPoints,
                writer,
                null,
                ConversationVisibilityResolver.basic(conversationState, syncPoints));

        // 非参与者伪造单聊 ID：纯 CPU O(1) 拒绝，零远程调用。
        assertNull(service.acknowledge("u3", "ios-1", "s:u1:u2", 10L, "op-forged"));
        verifyNoInteractions(conversations, conversationState, deliveryState, syncPoints, writer);

        when(conversationState.getConversationPublished("s:u1:u2"))
                .thenReturn(new ConversationStateStore.PublishedProgress(20L, 0L));
        when(deliveryState.advanceIfPresent("u2", "s:u1:u2", 20L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(20L, true, false));

        DeliverySeqUpdate first = service.acknowledge("u2", "ios-1", "s:u1:u2", 99L, "op-hot-1");

        assertNotNull(first);
        assertEquals(20L, first.getDeliveredSeq());
        verifyNoInteractions(conversations, syncPoints);
        verify(deliveryState, never()).advanceFromPersisted(any(), any(), anyLong(), anyLong());
        verify(writer).enqueue("u2", "s:u1:u2", 20L);

        // 热态乱序旧 ACK 短路，不触发 persistenceWriter。
        when(deliveryState.advanceIfPresent("u2", "s:u1:u2", 15L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(20L, false, true));
        DeliverySeqUpdate stale = service.acknowledge("u2", "ios-1", "s:u1:u2", 15L, "op-hot-stale");
        assertNotNull(stale);
        assertFalse(stale.isChanged());
        assertEquals(20L, stale.getDeliveredSeq());
        verify(writer, times(1)).enqueue("u2", "s:u1:u2", 20L);
    }

    @Test
    void coldFallbackShouldReadPersistedHistoryAndDeliveredWhenAdvanceIfPresentReturnsNull() {
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        DeliverySeqPersistenceWriter writer = mock(DeliverySeqPersistenceWriter.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        com.cheeseocean.im.common.api.message.MessageHistoryQueryService history =
                mock(com.cheeseocean.im.common.api.message.MessageHistoryQueryService.class);

        when(conversationState.getConversationPublished("s:u1:u2")).thenReturn(null);
        when(history.findMaxPersistedSeq("s:u1:u2", null)).thenReturn(16L);
        when(deliveryState.advanceIfPresent("u2", "s:u1:u2", 16L)).thenReturn(null);
        when(syncPoints.getDeliveredSeq("u2", "s:u1:u2")).thenReturn(11L);
        when(deliveryState.advanceFromPersisted("u2", "s:u1:u2", 16L, 11L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(16L, true, false));

        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                deliveryState,
                syncPoints,
                writer,
                null,
                ConversationVisibilityResolver.basic(conversationState, syncPoints),
                history);

        DeliverySeqUpdate result = service.acknowledge("u2", "ios-1", "s:u1:u2", 50L, "op-cold");

        assertNotNull(result);
        assertEquals(16L, result.getDeliveredSeq());
        verify(deliveryState).advanceIfPresent("u2", "s:u1:u2", 16L);
        verify(history).findMaxPersistedSeq("s:u1:u2", null);
        verify(syncPoints).getDeliveredSeq("u2", "s:u1:u2");
        verify(deliveryState).advanceFromPersisted("u2", "s:u1:u2", 16L, 11L);
        verify(writer).enqueue("u2", "s:u1:u2", 16L);
    }

    @Test
    void coldAckBelowPersistedDeliveryShouldRestoreWithoutPersistingOrNotifying() {
        String conversationId = "s:u1:u2";
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        DeliverySeqPersistenceWriter writer = mock(DeliverySeqPersistenceWriter.class);
        DeliveryNotificationBatchDispatcher batchDispatcher = mock(DeliveryNotificationBatchDispatcher.class);
        ControlNotificationDispatcher onlineDispatcher = mock(ControlNotificationDispatcher.class);
        when(conversationState.getConversationPublished(conversationId))
                .thenReturn(new ConversationStateStore.PublishedProgress(12L, 0L));
        when(syncPoints.getDeliveredSeq("u2", conversationId)).thenReturn(18L);
        when(deliveryState.advanceFromPersisted("u2", conversationId, 12L, 18L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(18L, false, true));
        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                deliveryState, syncPoints, writer, batchDispatcher,
                ConversationVisibilityResolver.basic(conversationState, syncPoints),
                null, onlineDispatcher);

        DeliverySeqUpdate result = service.acknowledge("u2", "ios-1", conversationId, 99L, "op-cold-stale");

        assertEquals(18L, result.getDeliveredSeq());
        assertFalse(result.isChanged());
        verify(syncPoints).getDeliveredSeq("u2", conversationId);
        verifyNoInteractions(writer, batchDispatcher, onlineDispatcher);
    }

    @Test
    void nonPrivateConversationsShouldReturnNullWithZeroStoreWriterNotificationAndDbCalls() {
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        GroupRepository groupRepo = mock(GroupRepository.class);
        GroupMemberRepository memberRepo = mock(GroupMemberRepository.class);
        GroupMemberEpochRepository epochRepo = mock(GroupMemberEpochRepository.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        DeliverySeqPersistenceWriter writer = mock(DeliverySeqPersistenceWriter.class);
        DeliveryNotificationBatchDispatcher batchDispatcher = mock(DeliveryNotificationBatchDispatcher.class);

        ConversationVisibilityResolver resolver = new ConversationVisibilityResolver(
                conversationState, syncPoints, groupRepo, memberRepo, epochRepo);
        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                deliveryState, syncPoints, writer, batchDispatcher, resolver, null, null);

        assertNull(service.acknowledge("u1", "ios-1", "g:crew", 30L, "op-g"));
        assertNull(service.acknowledge("u1", "ios-1", "n:u1", 10L, "op-n"));
        assertNull(service.acknowledge("u1", "ios-1", "ng:club", 20L, "op-ng"));

        verifyNoInteractions(conversationState, syncPoints,
                groupRepo, memberRepo, epochRepo, deliveryState, writer, batchDispatcher);
    }

    @Test
    void invalidDeviceAndNonCanonicalIdShouldBeRejectedWithoutSideEffects() {
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        DeliverySeqPersistenceWriter writer = mock(DeliverySeqPersistenceWriter.class);
        DeliveryNotificationBatchDispatcher batchDispatcher = mock(DeliveryNotificationBatchDispatcher.class);

        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                deliveryState,
                syncPoints,
                writer,
                batchDispatcher,
                ConversationVisibilityResolver.basic(conversationState, syncPoints));

        assertNull(service.acknowledge("u2", "", "s:u1:u2", 5L, "op-blank-dev"));
        assertNull(service.acknowledge("u2", "   ", "s:u1:u2", 5L, "op-space-dev"));
        assertNull(service.acknowledge("", "ios-1", "s:u1:u2", 5L, "op-blank-user"));
        assertNull(service.acknowledge("u2", "ios-1", "s:u1:u2", 0L, "op-zero-seq"));
        assertNull(service.acknowledge("u2", "ios-1", "s:u2:u1", 5L, "op-non-canonical"));
        assertNull(service.acknowledge("u3", "ios-1", "s:u1:u2", 5L, "op-forged"));
        assertNull(service.acknowledge("u2", "ios-1", "s::u2", 5L, "op-empty-peer"));
        verifyNoInteractions(conversationState, syncPoints, deliveryState, writer, batchDispatcher);
    }

    @Test
    void enqueueOrStoreFailureShouldAllowSafeRetryAndRepairHalfCommitWithoutDuplicateAdvancement() {
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        DeliverySeqPersistenceWriter writer = mock(DeliverySeqPersistenceWriter.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        ControlNotificationDispatcher onlineDispatcher = mock(ControlNotificationDispatcher.class);
        when(onlineDispatcher.dispatch(any())).thenReturn(true);
        DeliveryNotificationBatchDispatcher batchDispatcher =
                new DeliveryNotificationBatchDispatcher(1, 16, false);

        when(conversationState.getConversationPublished("s:u1:u2"))
                .thenReturn(new ConversationStateStore.PublishedProgress(12L, 0L));
        when(deliveryState.advanceIfPresent("u2", "s:u1:u2", 12L))
                .thenThrow(new IllegalStateException("redis write failed"))
                .thenReturn(new DeliveryStateStore.AdvanceResult(12L, true, false))
                .thenReturn(new DeliveryStateStore.AdvanceResult(12L, false, false));
        assertThrows(IllegalStateException.class,
                () -> new DeliveryStateServiceImpl(
                        deliveryState, syncPoints, writer, batchDispatcher,
                        ConversationVisibilityResolver.basic(conversationState, syncPoints),
                        null, onlineDispatcher)
                        .acknowledge("u2", "ios-1", "s:u1:u2", 12L, "op-redis-fail"));
        verifyNoInteractions(writer);

        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                deliveryState, syncPoints, writer, batchDispatcher,
                ConversationVisibilityResolver.basic(conversationState, syncPoints),
                null, onlineDispatcher);
        when(writer.enqueue("u2", "s:u1:u2", 12L))
                .thenThrow(new IllegalStateException("writer queue full"))
                .thenReturn(true);

        assertThrows(IllegalStateException.class,
                () -> service.acknowledge("u2", "ios-1", "s:u1:u2", 12L, "op-writer-fail"));

        DeliverySeqUpdate repaired = service.acknowledge("u2", "ios-1", "s:u1:u2", 12L, "op-writer-retry");
        assertNotNull(repaired);
        assertEquals(12L, repaired.getDeliveredSeq());
        assertFalse(repaired.isChanged());

        batchDispatcher.shutdown();
        verify(writer, times(2)).enqueue("u2", "s:u1:u2", 12L);
        verify(onlineDispatcher, times(1)).dispatch(any());
    }
}
