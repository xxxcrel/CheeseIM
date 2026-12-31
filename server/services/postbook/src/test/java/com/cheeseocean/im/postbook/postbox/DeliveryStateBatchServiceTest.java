package com.cheeseocean.im.postbook.postbox;

import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import com.cheeseocean.im.common.api.dto.conversation.DeliveryAckCommand;
import com.cheeseocean.im.common.api.dto.conversation.DeliverySeqUpdate;
import com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest;
import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.store.delivery.DeliveryStateStore;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link DeliveryStateServiceImpl#acknowledgeBatch(List)} 批量送达确认单测。
 *
 * @author xxxcrel
 */
class DeliveryStateBatchServiceTest {

    @Test
    @SuppressWarnings("unchecked")
    void acknowledgeBatchMultiUserPrivateHotPathShouldUseMaxSeqBatchAndAdvanceIfPresentBatch() {
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        DeliverySeqPersistenceWriter writer = mock(DeliverySeqPersistenceWriter.class);
        ControlNotificationDispatcher onlineDispatcher = mock(ControlNotificationDispatcher.class);
        when(onlineDispatcher.dispatchBatch(anyList())).thenReturn(List.of(true, true, true));

        when(conversationState.getConversationMaxSeqBatch(List.of("s:u1:u2", "s:u1:u3")))
                .thenReturn(Map.of("s:u1:u2", 20L, "s:u1:u3", 15L));
        when(deliveryState.advanceIfPresentBatch(List.of(
                new DeliveryStateStore.DeliveryAdvanceInput("u2", "s:u1:u2", 20L),
                new DeliveryStateStore.DeliveryAdvanceInput("u3", "s:u1:u3", 12L),
                new DeliveryStateStore.DeliveryAdvanceInput("u1", "s:u1:u2", 18L))))
                .thenReturn(List.of(
                        new DeliveryStateStore.AdvanceResult(20L, true, false),
                        new DeliveryStateStore.AdvanceResult(12L, true, false),
                        new DeliveryStateStore.AdvanceResult(18L, true, false)));

        DeliveryNotificationBatchDispatcher batchDispatcher =
                new DeliveryNotificationBatchDispatcher(1, 32, false);
        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                deliveryState, syncPoints, writer, batchDispatcher,
                ConversationVisibilityResolver.basic(conversationState, syncPoints),
                null, onlineDispatcher);

        List<DeliverySeqUpdate> results = service.acknowledgeBatch(List.of(
                new DeliveryAckCommand("u2", "ios-1", "s:u1:u2", 99L, "op-1"),
                new DeliveryAckCommand("u3", "android-1", "s:u1:u3", 12L, "op-2"),
                new DeliveryAckCommand("u1", "pc-1", "s:u1:u2", 18L, "op-3")));
        batchDispatcher.shutdown();

        assertEquals(3, results.size());
        assertEquals("u2", results.get(0).getRecipientUserId());
        assertEquals("ios-1", results.get(0).getDeviceId());
        assertEquals(20L, results.get(0).getDeliveredSeq());
        assertTrue(results.get(0).isChanged());

        assertEquals("u3", results.get(1).getRecipientUserId());
        assertEquals("android-1", results.get(1).getDeviceId());
        assertEquals(12L, results.get(1).getDeliveredSeq());
        assertTrue(results.get(1).isChanged());

        assertEquals("u1", results.get(2).getRecipientUserId());
        assertEquals("pc-1", results.get(2).getDeviceId());
        assertEquals(18L, results.get(2).getDeliveredSeq());
        assertTrue(results.get(2).isChanged());

        verify(conversationState, times(1)).getConversationMaxSeqBatch(List.of("s:u1:u2", "s:u1:u3"));
        verify(conversationState, never()).getConversationPublished(any());
        verify(conversationState, never()).getConversationPublishedBatch(anyList());
        verify(deliveryState, never()).advanceFromPersistedBatch(anyList());
        verifyNoInteractions(syncPoints);

        verify(writer).enqueue("u2", "s:u1:u2", 20L);
        verify(writer).enqueue("u3", "s:u1:u3", 12L);
        verify(writer).enqueue("u1", "s:u1:u2", 18L);

        ArgumentCaptor<List<ControlNotificationReq>> captor = ArgumentCaptor.forClass(List.class);
        verify(onlineDispatcher, times(1)).dispatchBatch(captor.capture());
        assertEquals(3, captor.getValue().size());
    }

    @Test
    @SuppressWarnings("unchecked")
    void acknowledgeBatchColdMissShouldRecoverPersistedDeliveredViaFindByIdsAndAdvanceFromPersistedBatch() {
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        DeliverySeqPersistenceWriter writer = mock(DeliverySeqPersistenceWriter.class);
        MessageHistoryQueryService history = mock(MessageHistoryQueryService.class);

        when(conversationState.getConversationMaxSeqBatch(List.of("s:u1:u2", "s:u2:u4", "s:u1:u3", "s:u1:u5")))
                .thenReturn(Map.of("s:u1:u2", 30L, "s:u2:u4", 40L));
        when(history.findMaxPersistedSeqBatch(anyList()))
                .thenReturn(Map.of("s:u1:u3", 25L, "s:u1:u5", 10L));

        when(deliveryState.advanceIfPresentBatch(List.of(
                new DeliveryStateStore.DeliveryAdvanceInput("u2", "s:u1:u2", 20L),
                new DeliveryStateStore.DeliveryAdvanceInput("u2", "s:u2:u4", 35L),
                new DeliveryStateStore.DeliveryAdvanceInput("u3", "s:u1:u3", 15L),
                new DeliveryStateStore.DeliveryAdvanceInput("u5", "s:u1:u5", 8L))))
                .thenReturn(Arrays.asList(
                        new DeliveryStateStore.AdvanceResult(20L, true, false),
                        null,
                        null,
                        null));

        UserConversationSyncPoint u2Conv4 = syncPoint("u2", "s:u2:u4", 30L);
        UserConversationSyncPoint u3Conv3 = syncPoint("u3", "s:u1:u3", 20L);
        when(syncPoints.findByIds("u2", List.of("s:u2:u4"))).thenReturn(List.of(u2Conv4));
        when(syncPoints.findByIds("u3", List.of("s:u1:u3"))).thenReturn(List.of(u3Conv3));
        when(syncPoints.findByIds("u5", List.of("s:u1:u5"))).thenReturn(List.of());

        when(deliveryState.advanceFromPersistedBatch(List.of(
                new DeliveryStateStore.DeliveryPersistedAdvanceInput("u2", "s:u2:u4", 35L, 30L),
                new DeliveryStateStore.DeliveryPersistedAdvanceInput("u3", "s:u1:u3", 15L, 20L),
                new DeliveryStateStore.DeliveryPersistedAdvanceInput("u5", "s:u1:u5", 8L, 0L))))
                .thenReturn(List.of(
                        new DeliveryStateStore.AdvanceResult(35L, true, false),
                        new DeliveryStateStore.AdvanceResult(20L, false, true),
                        new DeliveryStateStore.AdvanceResult(8L, true, false)));

        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                deliveryState, syncPoints, writer, null,
                ConversationVisibilityResolver.basic(conversationState, syncPoints),
                history);

        List<DeliverySeqUpdate> results = service.acknowledgeBatch(List.of(
                new DeliveryAckCommand("u2", "ios-1", "s:u1:u2", 20L, "op-1"),
                new DeliveryAckCommand("u2", "ios-1", "s:u2:u4", 35L, "op-2"),
                new DeliveryAckCommand("u3", "android-1", "s:u1:u3", 15L, "op-3"),
                new DeliveryAckCommand("u5", "pc-1", "s:u1:u5", 8L, "op-4")));

        assertEquals(4, results.size());
        assertEquals(20L, results.get(0).getDeliveredSeq());
        assertTrue(results.get(0).isChanged());
        assertEquals(35L, results.get(1).getDeliveredSeq());
        assertTrue(results.get(1).isChanged());
        assertEquals(20L, results.get(2).getDeliveredSeq());
        assertFalse(results.get(2).isChanged());
        assertEquals(8L, results.get(3).getDeliveredSeq());
        assertTrue(results.get(3).isChanged());

        ArgumentCaptor<List<SeqRangeRequest>> historyCaptor = ArgumentCaptor.forClass(List.class);
        verify(history, times(1)).findMaxPersistedSeqBatch(historyCaptor.capture());
        assertEquals(2, historyCaptor.getValue().size());

        verify(syncPoints).findByIds("u2", List.of("s:u2:u4"));
        verify(syncPoints).findByIds("u3", List.of("s:u1:u3"));
        verify(syncPoints).findByIds("u5", List.of("s:u1:u5"));
        verify(writer).enqueue("u2", "s:u1:u2", 20L);
        verify(writer).enqueue("u2", "s:u2:u4", 35L);
        verify(writer, never()).enqueue("u3", "s:u1:u3", 20L);
        verify(writer).enqueue("u5", "s:u1:u5", 8L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void acknowledgeBatchSameUserConversationMultiDeviceShouldPreservePositionalResponsesAndSameSeqRetry() {
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        DeliverySeqPersistenceWriter writer = mock(DeliverySeqPersistenceWriter.class);
        ControlNotificationDispatcher onlineDispatcher = mock(ControlNotificationDispatcher.class);
        when(onlineDispatcher.dispatchBatch(anyList())).thenReturn(List.of(true, true));

        when(conversationState.getConversationMaxSeqBatch(List.of("s:u1:u2")))
                .thenReturn(Map.of("s:u1:u2", 120L));
        when(deliveryState.advanceIfPresentBatch(List.of(
                new DeliveryStateStore.DeliveryAdvanceInput("u2", "s:u1:u2", 100L),
                new DeliveryStateStore.DeliveryAdvanceInput("u2", "s:u1:u2", 100L),
                new DeliveryStateStore.DeliveryAdvanceInput("u2", "s:u1:u2", 95L))))
                .thenReturn(List.of(
                        new DeliveryStateStore.AdvanceResult(100L, true, false),
                        new DeliveryStateStore.AdvanceResult(100L, false, false),
                        new DeliveryStateStore.AdvanceResult(100L, false, true)));

        DeliveryNotificationBatchDispatcher batchDispatcher =
                new DeliveryNotificationBatchDispatcher(1, 32, false);
        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                deliveryState, syncPoints, writer, batchDispatcher,
                ConversationVisibilityResolver.basic(conversationState, syncPoints),
                null, onlineDispatcher);

        List<DeliverySeqUpdate> results = service.acknowledgeBatch(List.of(
                new DeliveryAckCommand("u2", "mobile", "s:u1:u2", 100L, "op-1"),
                new DeliveryAckCommand("u2", "pc", "s:u1:u2", 100L, "op-2"),
                new DeliveryAckCommand("u2", "tablet", "s:u1:u2", 95L, "op-3")));
        batchDispatcher.shutdown();

        assertEquals(3, results.size());
        assertEquals("mobile", results.get(0).getDeviceId());
        assertEquals(100L, results.get(0).getDeliveredSeq());
        assertTrue(results.get(0).isChanged());

        assertEquals("pc", results.get(1).getDeviceId());
        assertEquals(100L, results.get(1).getDeliveredSeq());
        assertFalse(results.get(1).isChanged());

        assertEquals("tablet", results.get(2).getDeviceId());
        assertEquals(100L, results.get(2).getDeliveredSeq());
        assertFalse(results.get(2).isChanged());

        // mobile 推进 + pc 同水位重试补偿；tablet 乱序旧 ACK 短路不写不推。
        verify(writer, times(2)).enqueue("u2", "s:u1:u2", 100L);

        ArgumentCaptor<List<ControlNotificationReq>> captor = ArgumentCaptor.forClass(List.class);
        verify(onlineDispatcher, times(1)).dispatchBatch(captor.capture());
        List<ControlNotificationReq> sent = captor.getValue();
        assertEquals(2, sent.size());
        assertEquals("delivery:u2:mobile:s:u1:u2:100", sent.get(0).getDeliveryId());
        assertEquals("delivery:u2:pc:s:u1:u2:100", sent.get(1).getDeliveryId());
    }

    @Test
    void acknowledgeBatchShouldReturnPositionalNullForInvalidNonPrivateAndEmptyOrSingleFastPath() {
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        DeliverySeqPersistenceWriter writer = mock(DeliverySeqPersistenceWriter.class);

        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                deliveryState, syncPoints, writer, null,
                ConversationVisibilityResolver.basic(conversationState, syncPoints));

        assertTrue(service.acknowledgeBatch(null).isEmpty());
        assertTrue(service.acknowledgeBatch(List.of()).isEmpty());
        assertEquals(1, service.acknowledgeBatch(Arrays.asList((DeliveryAckCommand) null)).size());
        assertNull(service.acknowledgeBatch(Arrays.asList((DeliveryAckCommand) null)).get(0));

        // 全部非法/非单聊批量调用应零远程 IO。
        List<DeliverySeqUpdate> allRejected = service.acknowledgeBatch(Arrays.asList(
                null,
                new DeliveryAckCommand("u2", "", "s:u1:u2", 10L, "op-blank-dev"),
                new DeliveryAckCommand("u2", "ios-1", "g:crew", 10L, "op-group"),
                new DeliveryAckCommand("u2", "ios-1", "n:u2", 10L, "op-notif"),
                new DeliveryAckCommand("u2", "ios-1", "s:u2:u1", 10L, "op-non-canonical"),
                new DeliveryAckCommand("u9", "ios-1", "s:u1:u2", 10L, "op-forged"),
                new DeliveryAckCommand("u2", "ios-1", "s:u1:u2", 0L, "op-zero")));
        assertEquals(7, allRejected.size());
        for (DeliverySeqUpdate update : allRejected) {
            assertNull(update);
        }
        verifyNoInteractions(conversationState, deliveryState, syncPoints, writer);

        // 混合有效与无效项：保持严格位置对齐，仅有效且 publishedMaxSeq > 0 的项落盘。
        when(conversationState.getConversationMaxSeqBatch(List.of("s:u1:u2", "s:u1:u3")))
                .thenReturn(Map.of("s:u1:u2", 12L));
        when(deliveryState.advanceIfPresentBatch(List.of(
                new DeliveryStateStore.DeliveryAdvanceInput("u2", "s:u1:u2", 10L))))
                .thenReturn(List.of(new DeliveryStateStore.AdvanceResult(10L, true, false)));

        List<DeliverySeqUpdate> mixed = service.acknowledgeBatch(Arrays.asList(
                new DeliveryAckCommand("u1", "ios-1", "g:crew", 10L, "op-g"),
                new DeliveryAckCommand("u2", "ios-1", "s:u1:u2", 10L, "op-ok"),
                new DeliveryAckCommand("u3", "ios-1", "s:u1:u3", 10L, "op-no-watermark"),
                null));

        assertEquals(4, mixed.size());
        assertNull(mixed.get(0));
        assertNotNull(mixed.get(1));
        assertEquals(10L, mixed.get(1).getDeliveredSeq());
        assertNull(mixed.get(2));
        assertNull(mixed.get(3));
        verify(writer, times(1)).enqueue("u2", "s:u1:u2", 10L);
    }

    private static UserConversationSyncPoint syncPoint(String userId, String conversationId, long deliveredSeq) {
        UserConversationSyncPoint sp = new UserConversationSyncPoint();
        sp.setUserId(userId);
        sp.setConversationId(conversationId);
        sp.setDeliveredSeq(deliveredSeq);
        return sp;
    }
}
