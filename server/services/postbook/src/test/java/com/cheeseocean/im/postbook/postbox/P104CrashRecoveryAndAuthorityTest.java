package com.cheeseocean.im.postbook.postbox;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.dto.conversation.ConversationReadSnapshot;
import com.cheeseocean.im.common.api.dto.conversation.DeliverySeqUpdate;
import com.cheeseocean.im.common.api.dto.conversation.ReadSeqUpdate;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.store.delivery.DeliveryStateStore;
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
 * 3. 会话级 deliveredSeq 按 (userId, conversationId) 单调收敛，跨会话不串用。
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

        // 模拟 Redis 全冷：无 published / readSeq，持久 syncPoint 仅保留早先 readSeq=5。
        when(coldRedis.getUserReadSeq("u1", cid)).thenReturn(null);
        when(coldRedis.getConversationPublished(cid)).thenReturn(null);
        when(syncPointRepo.getReadSeq("u1", cid)).thenReturn(5L);
        when(syncPointRepo.findByIds("u1", List.of(cid))).thenReturn(List.of());

        // 持久历史存在 seq 1..12，未读数按 maxSeq(12) - max(readSeq(5), minSeq(0)) = 7 计算。
        when(historyQuery.findMaxPersistedSeq(cid, null)).thenReturn(12L);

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
        assertEquals(7L, snap.getUnreadCount(), "未读按 maxSeq - max(readSeq, minSeq) 计算");
        assertFalse(snap.isUnreadPendingCalibration());
    }

    @Test
    void readAckReplayAfterCrashAndRedisEvictionShouldRestorePersistenceMonotonically() {
        ConversationService conversationService = mock(ConversationService.class);
        UserConversationSyncPointRepository syncPointRepo = mock(UserConversationSyncPointRepository.class);
        UserConversationRepository convRepo = mock(UserConversationRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQuery = mock(MessageHistoryQueryService.class);

        String cid = "s:u1:u2";
        UserConversation uc = new UserConversation();
        uc.setOwnerUserId("u1");
        uc.setConversationId(cid);
        uc.setChatType(ChatType.PRIVATE.getCode());
        uc.setTargetId("u2");
        when(conversationService.getConversation("u1", cid)).thenReturn(uc);
        when(stateStore.getConversationPublished(cid))
                .thenReturn(new ConversationStateStore.PublishedProgress(12L, 0L));
        when(stateStore.getUserReadSeq("u1", cid)).thenReturn(12L);
        // 首次 ACK 已推进 Redis 至 12，但 writer 崩溃未落库；重放同水位 ACK(12) 时 Redis 返回 changed=false, readSeq=12。
        when(stateStore.advanceReadSeqOnly("u1", cid, 12L, 12L, 12L))
                .thenReturn(new ConversationStateStore.ReadState(12L, 0, false));

        ReadSeqPersistenceWriter readWriter = new ReadSeqPersistenceWriter(syncPointRepo, convRepo, 1, 8, false);
        ReadStateServiceImpl readService = new ReadStateServiceImpl(
                conversationService,
                stateStore,
                readWriter,
                null,
                ConversationVisibilityResolver.basic(stateStore, syncPointRepo),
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
    void conversationDeliveryAckShouldConvergeMonotonicallyPerUserConversation() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore convStateStore = mock(ConversationStateStore.class);
        DeliveryStateStore deliveryStateStore = mock(DeliveryStateStore.class);
        UserConversationSyncPointRepository syncPointRepo = mock(UserConversationSyncPointRepository.class);

        String cid = "s:u1:u2";
        UserConversation uc = new UserConversation();
        uc.setOwnerUserId("u2");
        uc.setConversationId(cid);
        uc.setChatType(ChatType.PRIVATE.getCode());
        uc.setTargetId("u1");
        when(conversationService.getConversation("u2", cid)).thenReturn(uc);
        when(convStateStore.getConversationPublished(cid))
                .thenReturn(new ConversationStateStore.PublishedProgress(20L, 0L));
        when(deliveryStateStore.advanceIfPresent("u2", cid, 15L)).thenReturn(null);
        when(deliveryStateStore.advanceIfPresent("u2", cid, 9L)).thenReturn(null);
        when(deliveryStateStore.advanceFromPersisted("u2", cid, 15L, 0L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(15L, true, false));
        when(deliveryStateStore.advanceFromPersisted("u2", cid, 9L, 0L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(15L, false, true));

        DeliverySeqPersistenceWriter deliveryWriter = new DeliverySeqPersistenceWriter(syncPointRepo, 1, 16, false);
        DeliveryStateServiceImpl deliveryService = new DeliveryStateServiceImpl(
                deliveryStateStore,
                syncPointRepo,
                deliveryWriter,
                null,
                ConversationVisibilityResolver.basic(convStateStore, syncPointRepo));

        DeliverySeqUpdate ios = deliveryService.acknowledge("u2", "ios-1", cid, 15L, "op-ios");
        DeliverySeqUpdate android = deliveryService.acknowledge("u2", "android-1", cid, 9L, "op-android");
        deliveryWriter.shutdown();

        assertEquals(15L, ios.getDeliveredSeq());
        assertEquals(15L, android.getDeliveredSeq());
        verify(syncPointRepo).updateDeliveredSeqBatch(anyList());
        assertTrue(ios.isChanged());
        assertFalse(android.isChanged());
    }
}
