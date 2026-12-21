package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.dto.conversation.ConversationReadSnapshot;
import com.cheeseocean.im.common.api.dto.conversation.DeliverySeqUpdate;
import com.cheeseocean.im.common.api.dto.conversation.ReadSeqUpdate;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.business.repository.DeviceConversationDeliveryRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.store.delivery.DeliveryStateStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P1-04 实例崩溃后权威来源恢复验证：
 * 1. UserMaxSeq 缓冲崩溃丢失 + Redis 热态清空后，可由持久消息历史精确重建 maxSeq 与未读且不翻倍；
 * 2. ReadSeq 缓冲崩溃丢失 + Redis 热态清空后，客户端重放已读 ACK 可单调补齐持久化，已读不回退；
 * 3. Device deliveredSeq 按 (userId, deviceId, conversationId) 严格隔离，跨设备不串用。
 */
class P104CrashRecoveryAndAuthorityTest {

    @Test
    void maxSeqAndUnreadShouldRebuildAccuratelyFromDurableHistoryAfterCrashAndHotCacheEviction() {
        ConversationService conversationService = mock(ConversationService.class);
        UserConversationSyncPointRepository syncPointRepo = mock(UserConversationSyncPointRepository.class);
        ConversationStateStore coldRedis = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQuery = mock(MessageHistoryQueryService.class);

        String cid = "s:u1:u2";
        UserConversation uc = new UserConversation();
        uc.setOwnerUserId("u1");
        uc.setConversationId(cid);
        uc.setChatType(ChatType.PRIVATE.getCode());
        uc.setTargetId("u2");
        when(conversationService.getConversations("u1", List.of(cid))).thenReturn(List.of(uc));

        // 模拟 UserMaxSeqPersistenceWriter 尚未落盘实例崩溃且 Redis 全冷：
        // Redis 无 userMaxSeq / userUnread / published，持久 syncPoint 仅保留早先 readSeq=5、maxSeq=0。
        when(coldRedis.getUserMaxSeq("u1", cid)).thenReturn(null);
        when(coldRedis.getUserReadSeq("u1", cid)).thenReturn(null);
        when(coldRedis.getUnreadOrNull("u1", cid)).thenReturn(null);
        when(coldRedis.getConversationPublished(cid)).thenReturn(null);
        when(syncPointRepo.getReadSeq("u1", cid)).thenReturn(5L);
        when(syncPointRepo.getMaxSeq("u1", cid)).thenReturn(0L);
        when(syncPointRepo.findByIds("u1", List.of(cid))).thenReturn(List.of());

        // 持久历史存在 seq 1..12，其中 (5, 12] 真实有效未读为 4 条。
        when(historyQuery.findMaxPersistedSeq(cid, null)).thenReturn(12L);
        when(historyQuery.countUnreadMessages(cid, "u1", 5L, 12L)).thenReturn(4L);

        ConversationSyncServiceImpl syncService = new ConversationSyncServiceImpl(
                conversationService,
                syncPointRepo,
                null,
                null,
                null,
                coldRedis,
                historyQuery,
                mock(ReadStateService.class));

        Map<String, ConversationReadSnapshot> snapshots = syncService.getConversationReadSnapshots("u1", List.of(cid));
        ConversationReadSnapshot snap = snapshots.get(cid);
        assertNotNull(snap);
        assertEquals(5L, snap.getReadSeq(), "已读水位来自持久 syncPoint，不回退");
        assertEquals(12L, snap.getMaxSeq(), "个人最高水位由持久历史重建");
        assertEquals(4L, snap.getUnreadCount(), "未读按持久历史精确重算，不翻倍");
        assertFalse(snap.isUnreadPendingCalibration());
        verify(coldRedis).warmUnreadState("u1", cid, 12L, 5L, 4);
    }

    @Test
    void readAckReplayAfterCrashAndRedisEvictionShouldRestorePersistenceMonotonically() {
        ConversationService conversationService = mock(ConversationService.class);
        UserConversationSyncPointRepository syncPointRepo = mock(UserConversationSyncPointRepository.class);
        UserConversationRepository convRepo = mock(UserConversationRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ConversationVersionLogRepository versionLogRepo = mock(ConversationVersionLogRepository.class);
        ConversationControlEventRepository controlEventRepo = mock(ConversationControlEventRepository.class);
        MessageHistoryQueryService historyQuery = mock(MessageHistoryQueryService.class);

        String cid = "s:u1:u2";
        UserConversation uc = new UserConversation();
        uc.setOwnerUserId("u1");
        uc.setConversationId(cid);
        uc.setChatType(ChatType.PRIVATE.getCode());
        uc.setTargetId("u2");
        when(conversationService.getConversation("u1", cid)).thenReturn(uc);
        when(stateStore.getUserMaxSeq("u1", cid)).thenReturn(12L);
        when(stateStore.getUserReadSeq("u1", cid)).thenReturn(12L);
        // 首次 ACK 已推进 Redis 至 12，但 writer 崩溃未落库；重放同水位 ACK(12) 时 Redis 返回 changed=false, readSeq=12。
        when(stateStore.advanceReadState("u1", cid, 12L, 12L, 12L))
                .thenReturn(new ConversationStateStore.ReadState(12L, 0, false));

        ReadSeqPersistenceWriter readWriter = new ReadSeqPersistenceWriter(syncPointRepo, convRepo, 1, 8, false);
        ReadStateServiceImpl readService = new ReadStateServiceImpl(
                conversationService,
                syncPointRepo,
                stateStore,
                readWriter,
                versionLogRepo,
                controlEventRepo,
                new ObjectMapper(),
                null,
                historyQuery);

        ReadSeqUpdate replay = readService.acknowledge("u1", cid, 12L);
        assertNotNull(replay);
        assertEquals(12L, replay.getReadSeq());
        readWriter.shutdown();

        // 即使 Redis 状态未变化（重复 ACK），仍补齐持久层同步位点并清零未读快照。
        verify(syncPointRepo).updateReadSeqBatch(
                List.of(new UserConversationSyncPointRepository.ReadSeqUpdate("u1", cid, 12L)));
        verify(convRepo).resetUnreadCountBatch(List.of(new UserConversationRepository.ConversationKey("u1", cid)));
    }

    @Test
    void deviceDeliveryAckShouldIsolatePerDeviceWithoutCrossDeviceBleed() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore convStateStore = mock(ConversationStateStore.class);
        DeliveryStateStore deliveryStateStore = mock(DeliveryStateStore.class);
        DeviceConversationDeliveryRepository deliveryRepo = mock(DeviceConversationDeliveryRepository.class);

        String cid = "s:u1:u2";
        UserConversation uc = new UserConversation();
        uc.setOwnerUserId("u2");
        uc.setConversationId(cid);
        uc.setChatType(ChatType.PRIVATE.getCode());
        uc.setTargetId("u1");
        when(conversationService.getConversation("u2", cid)).thenReturn(uc);
        when(convStateStore.getUserMaxSeq("u2", cid)).thenReturn(20L);
        when(deliveryStateStore.advance("u2", "ios-1", cid, 15L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(15L, true));
        when(deliveryStateStore.advance("u2", "android-1", cid, 9L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(9L, true));

        DeliverySeqPersistenceWriter deliveryWriter = new DeliverySeqPersistenceWriter(deliveryRepo, 1, 16, false);
        DeliveryStateServiceImpl deliveryService = new DeliveryStateServiceImpl(
                conversationService,
                deliveryStateStore,
                deliveryWriter,
                mock(ConversationControlEventRepository.class),
                null,
                null,
                ConversationVisibilityResolver.basic(convStateStore, mock(UserConversationSyncPointRepository.class)),
                new ObjectMapper(),
                DeliveryStateServiceImpl.DEFAULT_CONTROL_EVENT_TTL_DAYS,
                Runnable::run,
                false,
                null);

        DeliverySeqUpdate ios = deliveryService.acknowledge("u2", "ios-1", cid, 15L, "op-ios");
        DeliverySeqUpdate android = deliveryService.acknowledge("u2", "android-1", cid, 9L, "op-android");
        deliveryWriter.shutdown();

        assertEquals(15L, ios.getDeliveredSeq());
        assertEquals(9L, android.getDeliveredSeq());
        verify(deliveryRepo).updateDeliveredSeqBatch(anyList());
        assertTrue(ios.isChanged() && android.isChanged());
    }
}
