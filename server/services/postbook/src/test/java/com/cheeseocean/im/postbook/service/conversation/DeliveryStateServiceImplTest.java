package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import com.cheeseocean.im.common.api.dto.conversation.DeliverySeqUpdate;
import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.common.core.business.repository.DeviceConversationDeliveryRepository;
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
import java.util.concurrent.atomic.AtomicLong;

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
    void shouldClampToVisibleMaxAndPersistOnlyActualDeviceHighWatermark() {
        ConversationService conversations = mock(ConversationService.class);
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        DeviceConversationDeliveryRepository deliveryRepo = mock(DeviceConversationDeliveryRepository.class);
        DeliverySeqPersistenceWriter writer = mock(DeliverySeqPersistenceWriter.class);
        UserConversation conversation = privateConversation("s:u1:u2", "u1");
        when(conversations.getConversation("u2", "s:u1:u2")).thenReturn(conversation);
        when(conversationState.getUserMaxSeq("u2", "s:u1:u2")).thenReturn(12L);
        when(deliveryState.advanceFromPersisted("u2", "ios-1", "s:u1:u2", 12L, 0L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(12L, true, false));
        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                conversations, deliveryState, deliveryRepo, writer, null,
                ConversationVisibilityResolver.basic(conversationState, mock(UserConversationSyncPointRepository.class)));

        DeliverySeqUpdate result = service.acknowledge("u2", "ios-1", "s:u1:u2", 99L, "op-1");

        assertEquals(12L, result.getDeliveredSeq());
        verify(writer).enqueue("u2", "ios-1", "s:u1:u2", 12L);
    }

    @Test
    void shouldFallbackToPersistedUserMaxWhenRedisHotStateIsMissing() {
        ConversationService conversations = mock(ConversationService.class);
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        DeviceConversationDeliveryRepository deliveryRepo = mock(DeviceConversationDeliveryRepository.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        UserConversation conversation = privateConversation("s:u1:u2", "u1");
        when(conversations.getConversation("u2", "s:u1:u2")).thenReturn(conversation);
        when(syncPoints.getMaxSeq("u2", "s:u1:u2")).thenReturn(7L);
        when(deliveryState.advanceFromPersisted("u2", "ios-1", "s:u1:u2", 7L, 0L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(7L, true, false));
        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                conversations, deliveryState, deliveryRepo, mock(DeliverySeqPersistenceWriter.class), null,
                ConversationVisibilityResolver.basic(conversationState, syncPoints));

        DeliverySeqUpdate result = service.acknowledge("u2", "ios-1", "s:u1:u2", 99L, "op-2");

        assertEquals(7L, result.getDeliveredSeq());
        verify(deliveryState).advanceFromPersisted("u2", "ios-1", "s:u1:u2", 7L, 0L);
    }

    @Test
    void unchangedSameWatermarkRetryShouldRepairPersistenceAndDispatchOnlineWithoutControlOutbox() {
        ConversationService conversations = mock(ConversationService.class);
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        DeviceConversationDeliveryRepository deliveryRepo = mock(DeviceConversationDeliveryRepository.class);
        DeliverySeqPersistenceWriter writer = mock(DeliverySeqPersistenceWriter.class);
        ConversationControlEventRepository controlEvents = mock(ConversationControlEventRepository.class);
        ControlNotificationDispatcher onlineDispatcher = mock(ControlNotificationDispatcher.class);
        when(onlineDispatcher.dispatch(any(ControlNotificationReq.class))).thenReturn(true);

        UserConversation conversation = privateConversation("s:u1:u2", "u1");
        when(conversations.getConversation("u2", "s:u1:u2")).thenReturn(conversation);
        when(conversationState.getUserMaxSeq("u2", "s:u1:u2")).thenReturn(12L);
        when(deliveryRepo.findDeliveredSeq("u2", "ios-1", "s:u1:u2")).thenReturn(12L);
        when(deliveryState.advanceFromPersisted("u2", "ios-1", "s:u1:u2", 12L, 12L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(12L, false, false));

        DeliveryNotificationBatchDispatcher batchDispatcher =
                new DeliveryNotificationBatchDispatcher(1, 16, false);
        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                conversations, deliveryState, deliveryRepo, writer, batchDispatcher,
                ConversationVisibilityResolver.basic(conversationState, mock(UserConversationSyncPointRepository.class)),
                null, onlineDispatcher);

        long before = System.currentTimeMillis();
        DeliverySeqUpdate result = service.acknowledge("u2", "ios-1", "s:u1:u2", 12L, "op-retry");
        verifyNoInteractions(onlineDispatcher);
        batchDispatcher.shutdown();
        long after = System.currentTimeMillis();

        assertFalse(result.isChanged());
        verify(writer).enqueue("u2", "ios-1", "s:u1:u2", 12L);
        verifyNoInteractions(controlEvents);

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
        ConversationService conversations = mock(ConversationService.class);
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        DeviceConversationDeliveryRepository deliveryRepo = mock(DeviceConversationDeliveryRepository.class);
        DeliverySeqPersistenceWriter writer = mock(DeliverySeqPersistenceWriter.class);
        ConversationControlEventRepository controlEvents = mock(ConversationControlEventRepository.class);
        ControlNotificationDispatcher onlineDispatcher = mock(ControlNotificationDispatcher.class);
        when(onlineDispatcher.dispatchBatch(anyList())).thenReturn(List.of(Boolean.TRUE, Boolean.TRUE));

        when(conversations.getConversation("u2", "s:u1:u2"))
                .thenReturn(privateConversation("s:u1:u2", "u1"));
        when(conversations.getConversation("u3", "s:u1:u3"))
                .thenReturn(privateConversation("s:u1:u3", "u1"));
        when(conversationState.getUserMaxSeq("u2", "s:u1:u2")).thenReturn(20L);
        when(conversationState.getUserMaxSeq("u3", "s:u1:u3")).thenReturn(10L);

        when(deliveryState.advanceFromPersisted("u2", "ios-1", "s:u1:u2", 10L, 0L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(10L, true, false));
        when(deliveryState.advanceFromPersisted("u2", "ios-1", "s:u1:u2", 18L, 0L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(18L, true, false));
        when(deliveryState.advanceFromPersisted("u2", "ios-1", "s:u1:u2", 15L, 0L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(18L, false, true));
        when(deliveryState.advanceFromPersisted("u3", "android-1", "s:u1:u3", 8L, 0L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(8L, true, false));

        DeliveryNotificationBatchDispatcher batchDispatcher =
                new DeliveryNotificationBatchDispatcher(1, 32, false);
        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                conversations, deliveryState, deliveryRepo, writer, batchDispatcher,
                ConversationVisibilityResolver.basic(conversationState, mock(UserConversationSyncPointRepository.class)),
                null, onlineDispatcher);

        // 同设备同会话连续 ACK 10 -> 18，再收到乱序旧 ACK 15（短路）；另一会话设备 ACK 8。
        assertEquals(10L, service.acknowledge("u2", "ios-1", "s:u1:u2", 10L, "op-10").getDeliveredSeq());
        assertEquals(18L, service.acknowledge("u2", "ios-1", "s:u1:u2", 18L, "op-18").getDeliveredSeq());
        DeliverySeqUpdate stale = service.acknowledge("u2", "ios-1", "s:u1:u2", 15L, "op-15");
        assertFalse(stale.isChanged());
        assertEquals(18L, stale.getDeliveredSeq());
        assertEquals(8L, service.acknowledge("u3", "android-1", "s:u1:u3", 8L, "op-8").getDeliveredSeq());

        // 刷排前全部异步入队，零同步通知，零 Outbox 交互。
        verifyNoInteractions(onlineDispatcher, controlEvents);
        batchDispatcher.shutdown();

        verifyNoInteractions(controlEvents);
        verify(writer, times(1)).enqueue("u2", "ios-1", "s:u1:u2", 10L);
        verify(writer, times(1)).enqueue("u2", "ios-1", "s:u1:u2", 18L);
        verify(writer, never()).enqueue("u2", "ios-1", "s:u1:u2", 15L);
        verify(writer, times(1)).enqueue("u3", "android-1", "s:u1:u3", 8L);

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
    void privateHotOneRttShouldSkipGetUserMaxSeqAndCacheAuthorizedPrivateViewWithoutCachingNullOrException() {
        ConversationService conversations = mock(ConversationService.class);
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        DeviceConversationDeliveryRepository deliveryRepo = mock(DeviceConversationDeliveryRepository.class);
        DeliverySeqPersistenceWriter writer = mock(DeliverySeqPersistenceWriter.class);
        AtomicLong clock = new AtomicLong(1_000L);

        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                conversations,
                deliveryState,
                deliveryRepo,
                writer,
                null,
                ConversationVisibilityResolver.basic(conversationState, mock(UserConversationSyncPointRepository.class)),
                null,
                null,
                clock::get);

        // 1. 非参与者伪造单聊 ID：纯 CPU O(1) 拒绝，零远程调用。
        assertNull(service.acknowledge("u3", "ios-1", "s:u1:u2", 10L, "op-forged"));
        verifyNoInteractions(conversations, conversationState, deliveryState, deliveryRepo, writer);

        // 2. getConversation 返回 null 时永不缓存，返回 null；抛异常时同样不缓存。
        when(conversations.getConversation("u2", "s:u1:u2"))
                .thenReturn(null)
                .thenThrow(new IllegalStateException("redis timeout"))
                .thenReturn(privateConversation("s:u1:u2", "u1"));
        assertNull(service.acknowledge("u2", "ios-1", "s:u1:u2", 10L, "op-null"));
        assertThrows(IllegalStateException.class,
                () -> service.acknowledge("u2", "ios-1", "s:u1:u2", 10L, "op-err"));

        // 3. 会话就绪且命中单槽 uc:s 热 m（advanceWithinHotMax 非空）：零 getUserMaxSeq，5s 内连续两次回执仅查 1 次 getConversation。
        when(deliveryState.advanceWithinHotMax("u2", "ios-1", "s:u1:u2", 99L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(12L, true, false));
        when(deliveryState.advanceWithinHotMax("u2", "ios-1", "s:u1:u2", 25L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(20L, true, false));

        DeliverySeqUpdate first = service.acknowledge("u2", "ios-1", "s:u1:u2", 99L, "op-hot-1");
        clock.addAndGet(2_000L);
        DeliverySeqUpdate second = service.acknowledge("u2", "ios-1", "s:u1:u2", 25L, "op-hot-2");

        assertNotNull(first);
        assertEquals(12L, first.getDeliveredSeq());
        assertNotNull(second);
        assertEquals(20L, second.getDeliveredSeq());
        // 前两次为 null / 异常，第 3 次首次成功后写入 L1，第 4 次直接命中 L1 -> 总计仅 3 次 getConversation。
        verify(conversations, times(3)).getConversation("u2", "s:u1:u2");
        verifyNoInteractions(conversationState, deliveryRepo);
        verify(deliveryState, never()).advanceFromPersisted(any(), any(), any(), anyLong(), anyLong());
        verify(writer).enqueue("u2", "ios-1", "s:u1:u2", 12L);
        verify(writer).enqueue("u2", "ios-1", "s:u1:u2", 20L);

        // 4. 热态乱序旧 ACK 短路，不触发 persistenceWriter；超过 5s TTL 后重新加载视图。
        when(deliveryState.advanceWithinHotMax("u2", "ios-1", "s:u1:u2", 15L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(20L, false, true));
        clock.addAndGet(4_000L); // 总计 +6s > 5s TTL
        DeliverySeqUpdate stale = service.acknowledge("u2", "ios-1", "s:u1:u2", 15L, "op-hot-stale");
        assertNotNull(stale);
        assertFalse(stale.isChanged());
        assertEquals(20L, stale.getDeliveredSeq());
        verify(conversations, times(4)).getConversation("u2", "s:u1:u2");
        verify(writer, times(1)).enqueue("u2", "ios-1", "s:u1:u2", 20L);
    }

    @Test
    void coldFallbackShouldUseResolveAckWatermarkAndAdvanceWhenAdvanceWithinHotMaxReturnsNull() {
        ConversationService conversations = mock(ConversationService.class);
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        DeviceConversationDeliveryRepository deliveryRepo = mock(DeviceConversationDeliveryRepository.class);
        DeliverySeqPersistenceWriter writer = mock(DeliverySeqPersistenceWriter.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);

        when(conversations.getConversation("u2", "s:u1:u2"))
                .thenReturn(privateConversation("s:u1:u2", "u1"));
        when(deliveryState.advanceWithinHotMax("u2", "ios-1", "s:u1:u2", 50L)).thenReturn(null);
        when(conversationState.getUserMaxSeq("u2", "s:u1:u2")).thenReturn(null);
        when(syncPoints.getMaxSeq("u2", "s:u1:u2")).thenReturn(16L);
        when(deliveryRepo.findDeliveredSeq("u2", "ios-1", "s:u1:u2")).thenReturn(11L);
        when(deliveryState.advanceFromPersisted("u2", "ios-1", "s:u1:u2", 16L, 11L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(16L, true, false));

        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                conversations,
                deliveryState,
                deliveryRepo,
                writer,
                null,
                ConversationVisibilityResolver.basic(conversationState, syncPoints));

        DeliverySeqUpdate result = service.acknowledge("u2", "ios-1", "s:u1:u2", 50L, "op-cold");

        assertNotNull(result);
        assertEquals(16L, result.getDeliveredSeq());
        verify(deliveryState).advanceWithinHotMax("u2", "ios-1", "s:u1:u2", 50L);
        verify(conversationState, atLeastOnce()).getUserMaxSeq("u2", "s:u1:u2");
        verify(syncPoints).getMaxSeq("u2", "s:u1:u2");
        verify(deliveryRepo).findDeliveredSeq("u2", "ios-1", "s:u1:u2");
        verify(deliveryState).advanceFromPersisted("u2", "ios-1", "s:u1:u2", 16L, 11L);
        verify(writer).enqueue("u2", "ios-1", "s:u1:u2", 16L);
    }

    @Test
    void coldAckBelowSameDeviceDeliveryShouldRestoreWithoutPersistingOrNotifying() {
        String conversationId = "s:u1:u2";
        ConversationService conversations = mock(ConversationService.class);
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        DeviceConversationDeliveryRepository deliveryRepo = mock(DeviceConversationDeliveryRepository.class);
        DeliverySeqPersistenceWriter writer = mock(DeliverySeqPersistenceWriter.class);
        DeliveryNotificationBatchDispatcher batchDispatcher = mock(DeliveryNotificationBatchDispatcher.class);
        ControlNotificationDispatcher onlineDispatcher = mock(ControlNotificationDispatcher.class);
        when(conversations.getConversation("u2", conversationId)).thenReturn(privateConversation(conversationId, "u1"));
        when(conversationState.getUserMaxSeq("u2", conversationId)).thenReturn(12L);
        when(deliveryRepo.findDeliveredSeq("u2", "ios-1", conversationId)).thenReturn(18L);
        when(deliveryState.advanceFromPersisted("u2", "ios-1", conversationId, 12L, 18L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(18L, false, true));
        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                conversations, deliveryState, deliveryRepo, writer, batchDispatcher,
                ConversationVisibilityResolver.basic(conversationState, mock(UserConversationSyncPointRepository.class)),
                null, onlineDispatcher);

        DeliverySeqUpdate result = service.acknowledge("u2", "ios-1", conversationId, 99L, "op-cold-stale");

        assertEquals(18L, result.getDeliveredSeq());
        assertFalse(result.isChanged());
        verify(deliveryRepo).findDeliveredSeq("u2", "ios-1", conversationId);
        verifyNoInteractions(writer, batchDispatcher, onlineDispatcher);
    }

    @Test
    void nonPrivateConversationsShouldReturnNullWithZeroStoreWriterNotificationAndDbCalls() {
        ConversationService conversations = mock(ConversationService.class);
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        GroupRepository groupRepo = mock(GroupRepository.class);
        GroupMemberRepository memberRepo = mock(GroupMemberRepository.class);
        GroupMemberEpochRepository epochRepo = mock(GroupMemberEpochRepository.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        DeviceConversationDeliveryRepository deliveryRepo = mock(DeviceConversationDeliveryRepository.class);
        DeliverySeqPersistenceWriter writer = mock(DeliverySeqPersistenceWriter.class);
        DeliveryNotificationBatchDispatcher batchDispatcher = mock(DeliveryNotificationBatchDispatcher.class);

        ConversationVisibilityResolver resolver = new ConversationVisibilityResolver(
                conversationState, syncPoints, groupRepo, memberRepo, epochRepo);
        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                conversations, deliveryState, deliveryRepo, writer, batchDispatcher, resolver, null, null);

        assertNull(service.acknowledge("u1", "ios-1", "g:crew", 30L, "op-g"));
        assertNull(service.acknowledge("u1", "ios-1", "n:u1", 10L, "op-n"));
        assertNull(service.acknowledge("u1", "ios-1", "ng:club", 20L, "op-ng"));

        verifyNoInteractions(conversations, conversationState, syncPoints,
                groupRepo, memberRepo, epochRepo, deliveryState, deliveryRepo, writer, batchDispatcher);
    }

    @Test
    void invalidDeviceNonCanonicalIdAndNonPrivateStoredViewShouldBeRejectedWithoutSideEffects() {
        ConversationService conversations = mock(ConversationService.class);
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        DeviceConversationDeliveryRepository deliveryRepo = mock(DeviceConversationDeliveryRepository.class);
        DeliverySeqPersistenceWriter writer = mock(DeliverySeqPersistenceWriter.class);
        DeliveryNotificationBatchDispatcher batchDispatcher = mock(DeliveryNotificationBatchDispatcher.class);

        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                conversations,
                deliveryState,
                deliveryRepo,
                writer,
                batchDispatcher,
                ConversationVisibilityResolver.basic(conversationState, syncPoints));

        // 1. 空白/非法参数与错误设备 ID、非规范/伪造单聊 ID：零远程调用与零状态写入。
        assertNull(service.acknowledge("u2", "", "s:u1:u2", 5L, "op-blank-dev"));
        assertNull(service.acknowledge("u2", "   ", "s:u1:u2", 5L, "op-space-dev"));
        assertNull(service.acknowledge("", "ios-1", "s:u1:u2", 5L, "op-blank-user"));
        assertNull(service.acknowledge("u2", "ios-1", "s:u1:u2", 0L, "op-zero-seq"));
        assertNull(service.acknowledge("u2", "ios-1", "s:u2:u1", 5L, "op-non-canonical"));
        assertNull(service.acknowledge("u3", "ios-1", "s:u1:u2", 5L, "op-forged"));
        assertNull(service.acknowledge("u2", "ios-1", "s::u2", 5L, "op-empty-peer"));
        verifyNoInteractions(conversations, conversationState, syncPoints, deliveryState, writer, batchDispatcher);

        // 2. 存储视图非 PRIVATE（例如脏数据或跨类型伪造）：不得返回或缓存，且零写入/零通知。
        UserConversation nonPrivate = new UserConversation();
        nonPrivate.setConversationId("s:u1:u2");
        nonPrivate.setChatType(ChatType.GROUP.getCode());
        nonPrivate.setTargetId("u1");
        when(conversations.getConversation("u2", "s:u1:u2")).thenReturn(nonPrivate);

        assertNull(service.acknowledge("u2", "ios-1", "s:u1:u2", 5L, "op-non-private-1"));
        assertNull(service.acknowledge("u2", "ios-1", "s:u1:u2", 5L, "op-non-private-2"));
        verify(conversations, times(2)).getConversation("u2", "s:u1:u2");
        verifyNoInteractions(conversationState, syncPoints, deliveryState, writer, batchDispatcher);
    }

    @Test
    void enqueueOrStoreFailureShouldAllowSafeRetryAndRepairHalfCommitWithoutDuplicateAdvancement() {
        ConversationService conversations = mock(ConversationService.class);
        ConversationStateStore conversationState = mock(ConversationStateStore.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        DeviceConversationDeliveryRepository deliveryRepo = mock(DeviceConversationDeliveryRepository.class);
        DeliverySeqPersistenceWriter writer = mock(DeliverySeqPersistenceWriter.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        ControlNotificationDispatcher onlineDispatcher = mock(ControlNotificationDispatcher.class);
        when(onlineDispatcher.dispatch(any())).thenReturn(true);
        DeliveryNotificationBatchDispatcher batchDispatcher =
                new DeliveryNotificationBatchDispatcher(1, 16, false);

        when(conversations.getConversation("u2", "s:u1:u2"))
                .thenReturn(privateConversation("s:u1:u2", "u1"));
        // 1. Redis 热态写入失败时向上传播异常且不入队写库与通知；随后重试恢复。
        when(deliveryState.advanceWithinHotMax("u2", "ios-1", "s:u1:u2", 12L))
                .thenThrow(new IllegalStateException("redis write failed"))
                .thenReturn(new DeliveryStateStore.AdvanceResult(12L, true, false))
                .thenReturn(new DeliveryStateStore.AdvanceResult(12L, false, false));
        assertThrows(IllegalStateException.class,
                () -> new DeliveryStateServiceImpl(
                        conversations, deliveryState, deliveryRepo, writer, batchDispatcher,
                        ConversationVisibilityResolver.basic(conversationState, syncPoints),
                        null, onlineDispatcher)
                        .acknowledge("u2", "ios-1", "s:u1:u2", 12L, "op-redis-fail"));
        verifyNoInteractions(writer);

        // 2. Redis 已推进(changed=true)但 writer 入队失败：抛出异常不返回成功；同水位重试(changed=false)补写修复半提交。
        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                conversations, deliveryState, deliveryRepo, writer, batchDispatcher,
                ConversationVisibilityResolver.basic(conversationState, syncPoints),
                null, onlineDispatcher);
        when(writer.enqueue("u2", "ios-1", "s:u1:u2", 12L))
                .thenThrow(new IllegalStateException("writer queue full"))
                .thenReturn(true);

        assertThrows(IllegalStateException.class,
                () -> service.acknowledge("u2", "ios-1", "s:u1:u2", 12L, "op-writer-fail"));

        DeliverySeqUpdate repaired = service.acknowledge("u2", "ios-1", "s:u1:u2", 12L, "op-writer-retry");
        assertNotNull(repaired);
        assertEquals(12L, repaired.getDeliveredSeq());
        assertFalse(repaired.isChanged());

        batchDispatcher.shutdown();
        verify(writer, times(2)).enqueue("u2", "ios-1", "s:u1:u2", 12L);
        verify(onlineDispatcher, times(1)).dispatch(any());
    }

    private static UserConversation privateConversation(String conversationId, String targetId) {
        UserConversation conversation = new UserConversation();
        conversation.setConversationId(conversationId);
        conversation.setChatType(ChatType.PRIVATE.getCode());
        conversation.setTargetId(targetId);
        return conversation;
    }
}
