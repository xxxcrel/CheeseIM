package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.business.domain.ConversationVersionLog;
import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.GroupMemberEpoch;
import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dto.conversation.ReadSeqUpdate;
import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ControlEventDeliveryStateEnum;
import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.common.api.enums.GroupStatusEnum;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class ReadStateServiceImplTest {

    @Test
    void acknowledgeShouldClampToMaxSeqWriteVersionLogAndReturnPrivateTargets() {
        ConversationService conversationService = mock(ConversationService.class);
        UserConversationSyncPointRepository syncPointRepository = mock(UserConversationSyncPointRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ReadSeqPersistenceWriter writer = mock(ReadSeqPersistenceWriter.class);
        ConversationVersionLogRepository versionLogRepository = mock(ConversationVersionLogRepository.class);
        UserConversation conversation = new UserConversation();
        conversation.setConversationId("s:u1:u2");
        conversation.setChatType(ChatType.PRIVATE.getCode());
        conversation.setTargetId("u2");
        when(conversationService.getConversation("u1", "s:u1:u2")).thenReturn(conversation);
        when(stateStore.getUserReadSeq("u1", "s:u1:u2")).thenReturn(3L);
        when(stateStore.getUserMaxSeq("u1", "s:u1:u2")).thenReturn(10L);
        when(stateStore.advanceReadState("u1", "s:u1:u2", 99L, 3L, 10L))
                .thenReturn(new ConversationStateStore.ReadState(10L, 0, true));

        ReadStateServiceImpl service = createService(conversationService,
                syncPointRepository, stateStore, writer, versionLogRepository);

        ReadSeqUpdate result = service.acknowledge("u1", "s:u1:u2", 99L);

        assertTrue(result.isChanged());
        assertEquals(10L, result.getReadSeq());
        assertEquals(List.of("u1", "u2"), result.getNotifyUserIds());
        verify(stateStore).advanceReadState("u1", "s:u1:u2", 99L, 3L, 10L);
        verify(writer).enqueue("u1", "s:u1:u2", 10L);
        verify(versionLogRepository).appendIdempotent(
                "u1", "s:u1:u2", ConversationVersionOperation.READ_STATE_UPDATED, "read:u1:s:u1:u2:10");
    }

    @Test
    void acknowledgeShouldRejectInvisibleConversation() {
        ConversationService conversationService = mock(ConversationService.class);
        when(conversationService.getConversation("u1", "s:u1:u2")).thenReturn(null);
        ReadStateServiceImpl service = createService(conversationService,
                mock(UserConversationSyncPointRepository.class),
                mock(ConversationStateStore.class), mock(ReadSeqPersistenceWriter.class),
                mock(ConversationVersionLogRepository.class));

        assertNull(service.acknowledge("u1", "s:u1:u2", 1L));
    }

    @Test
    void acknowledgeShouldKeepExistingCursorWhenRequestDoesNotAdvance() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ReadSeqPersistenceWriter writer = mock(ReadSeqPersistenceWriter.class);
        ConversationVersionLogRepository versionLogRepository = mock(ConversationVersionLogRepository.class);
        ConversationControlEventRepository outbox = mock(ConversationControlEventRepository.class);
        UserConversation conversation = new UserConversation();
        conversation.setConversationId("g:crew");
        conversation.setChatType(ChatType.GROUP.getCode());
        when(conversationService.getConversation("u1", "g:crew")).thenReturn(conversation);
        when(stateStore.getUserReadSeq("u1", "g:crew")).thenReturn(7L);
        when(stateStore.getUserMaxSeq("u1", "g:crew")).thenReturn(10L);
        when(stateStore.advanceReadState("u1", "g:crew", 6L, 7L, 10L))
                .thenReturn(new ConversationStateStore.ReadState(7L, 3, false));
        ReadStateServiceImpl service = createService(conversationService,
                mock(UserConversationSyncPointRepository.class),
                stateStore, writer, versionLogRepository, outbox, null, new ObjectMapper(), null, null);

        ReadSeqUpdate result = service.acknowledge("u1", "g:crew", 6L);

        assertFalse(result.isChanged());
        assertEquals(7L, result.getReadSeq());
        assertTrue(result.getNotifyUserIds().isEmpty());
        verify(stateStore).advanceReadState("u1", "g:crew", 6L, 7L, 10L);
        verify(writer).enqueue("u1", "g:crew", 7L, false);
        verify(stateStore, never()).setUserReadSeq("u1", "g:crew", 6L);
        verify(versionLogRepository, never()).appendIdempotent(any(), any(), any(), any());
        verify(outbox, never()).appendPartitioned(any());
    }

    @Test
    void acknowledgeShouldUseAtomicStoreResultWhenConcurrentMessageAdvancesMaxSeq() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ReadSeqPersistenceWriter writer = mock(ReadSeqPersistenceWriter.class);
        ConversationVersionLogRepository versionLogRepository = mock(ConversationVersionLogRepository.class);
        UserConversation conversation = new UserConversation();
        conversation.setConversationId("g:crew");
        conversation.setChatType(ChatType.GROUP.getCode());
        when(conversationService.getConversation("u1", "g:crew")).thenReturn(conversation);
        when(stateStore.getUserReadSeq("u1", "g:crew")).thenReturn(3L);
        when(stateStore.getUserMaxSeq("u1", "g:crew")).thenReturn(10L);
        when(stateStore.advanceReadState("u1", "g:crew", 10L, 3L, 10L))
                .thenReturn(new ConversationStateStore.ReadState(10L, 1, true));
        ReadStateServiceImpl service = createService(conversationService,
                mock(UserConversationSyncPointRepository.class),
                stateStore, writer, versionLogRepository);

        ReadSeqUpdate result = service.acknowledge("u1", "g:crew", 10L);

        assertEquals(10L, result.getReadSeq());
        assertTrue(result.isChanged());
        verify(writer).enqueue("u1", "g:crew", 10L, false);
        verify(versionLogRepository).appendIdempotent(
                "u1", "g:crew", ConversationVersionOperation.READ_STATE_UPDATED, "read:u1:g:crew:10");
    }

    @Test
    void partialReadShouldComputeExactRemainingUnreadFromHistoryAndSkipMongoUnreadReset() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ReadSeqPersistenceWriter writer = mock(ReadSeqPersistenceWriter.class);
        ConversationVersionLogRepository versionLogRepository = mock(ConversationVersionLogRepository.class);
        MessageHistoryQueryService historyQueryService =
                mock(MessageHistoryQueryService.class);
        UserConversation conversation = privateConversation("s:u1:u2", "u2");
        when(conversationService.getConversation("u1", "s:u1:u2")).thenReturn(conversation);
        when(stateStore.getUserReadSeq("u1", "s:u1:u2")).thenReturn(2L);
        when(stateStore.getUserMaxSeq("u1", "s:u1:u2")).thenReturn(10L);
        when(historyQueryService.countUnreadMessages("s:u1:u2", "u1", 6L, 10L)).thenReturn(1L);
        when(stateStore.advanceReadState("u1", "s:u1:u2", 6L, 2L, 10L, 1))
                .thenReturn(new ConversationStateStore.ReadState(6L, 1, true));

        ReadStateServiceImpl service = createService(
                conversationService,
                mock(UserConversationSyncPointRepository.class), stateStore, writer,
                versionLogRepository, null, null, null, null, historyQueryService);

        ReadSeqUpdate result = service.acknowledge("u1", "s:u1:u2", 6L);

        assertTrue(result.isChanged());
        assertEquals(6L, result.getReadSeq());
        verify(stateStore).advanceReadState("u1", "s:u1:u2", 6L, 2L, 10L, 1);
        verify(writer).enqueue("u1", "s:u1:u2", 6L, false);
    }

    @Test
    void partialReadShouldStillAdvanceReadSeqWhenHistoryCountThrows() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ReadSeqPersistenceWriter writer = mock(ReadSeqPersistenceWriter.class);
        ConversationVersionLogRepository versionLogRepository = mock(ConversationVersionLogRepository.class);
        MessageHistoryQueryService historyQueryService =
                mock(MessageHistoryQueryService.class);
        UserConversation conversation = privateConversation("s:u1:u2", "u2");
        when(conversationService.getConversation("u1", "s:u1:u2")).thenReturn(conversation);
        when(stateStore.getUserReadSeq("u1", "s:u1:u2")).thenReturn(2L);
        when(stateStore.getUserMaxSeq("u1", "s:u1:u2")).thenReturn(10L);
        when(historyQueryService.countUnreadMessages("s:u1:u2", "u1", 6L, 10L))
                .thenThrow(new IllegalStateException("history timeout"));
        when(stateStore.advanceReadState("u1", "s:u1:u2", 6L, 2L, 10L))
                .thenReturn(new ConversationStateStore.ReadState(6L, 0, true));

        ReadStateServiceImpl service = createService(
                conversationService,
                mock(UserConversationSyncPointRepository.class), stateStore, writer,
                versionLogRepository, null, null, null, null, historyQueryService);

        ReadSeqUpdate result = service.acknowledge("u1", "s:u1:u2", 6L);

        assertTrue(result.isChanged());
        assertEquals(6L, result.getReadSeq());
        verify(stateStore).advanceReadState("u1", "s:u1:u2", 6L, 2L, 10L);
        verify(writer).enqueue("u1", "s:u1:u2", 6L, false);
    }

    @Test
    void versionLogFailureAfterHotReadAdvanceShouldRepairOnSameAckRetryWithoutDuplicateVersion() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ReadSeqPersistenceWriter writer = mock(ReadSeqPersistenceWriter.class);
        InMemoryIdempotentVersionLogRepo versionLogRepo = new InMemoryIdempotentVersionLogRepo();
        InMemoryControlEventOutbox outbox = new InMemoryControlEventOutbox();
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        when(dispatcher.dispatch(any(ControlNotificationReq.class))).thenReturn(true);

        UserConversation conversation = privateConversation("s:u1:u2", "u2");
        when(conversationService.getConversation("u1", "s:u1:u2")).thenReturn(conversation);
        when(stateStore.getUserMaxSeq("u1", "s:u1:u2")).thenReturn(10L);
        // 第 1 次推进热水位成功（changed=true），第 2 次同水位重试水位不变（changed=false）。
        when(stateStore.getUserReadSeq("u1", "s:u1:u2")).thenReturn(3L, 10L);
        when(stateStore.advanceReadState("u1", "s:u1:u2", 10L, 3L, 10L))
                .thenReturn(new ConversationStateStore.ReadState(10L, 0, true));
        when(stateStore.advanceReadState("u1", "s:u1:u2", 10L, 10L, 10L))
                .thenReturn(new ConversationStateStore.ReadState(10L, 0, false));

        versionLogRepo.failNext.set(true);
        ReadStateServiceImpl service = createService(
                conversationService,
                mock(UserConversationSyncPointRepository.class), stateStore, writer,
                versionLogRepo, outbox, null, new ObjectMapper(), dispatcher, null);

        assertThrows(IllegalStateException.class, () -> service.acknowledge("u1", "s:u1:u2", 10L));
        assertEquals(0, versionLogRepo.byKey.size());
        assertEquals(0, outbox.byId.size());

        // 重试相同 ACK：尽管热水位未再变化，仍补齐 version-log、outbox 与在线通知。
        ReadSeqUpdate repaired = service.acknowledge("u1", "s:u1:u2", 10L);
        assertFalse(repaired.isChanged());
        assertEquals(10L, repaired.getReadSeq());
        assertEquals(1, versionLogRepo.byKey.size());
        assertEquals(1L, versionLogRepo.versionSeq.get());
        assertEquals(1, outbox.byId.size());
        ConversationControlEvent stored = outbox.byId.get("read:u1:s:u1:u2:10");
        assertEquals(ControlEventDeliveryStateEnum.DELIVERED, stored.getDeliveryState());
        verify(dispatcher, times(2)).dispatch(any(ControlNotificationReq.class));
    }

    @Test
    void outboxFailureAfterVersionLogSuccessShouldPropagateAndRepairOnRetryWithoutDuplicates() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ReadSeqPersistenceWriter writer = mock(ReadSeqPersistenceWriter.class);
        InMemoryIdempotentVersionLogRepo versionLogRepo = new InMemoryIdempotentVersionLogRepo();
        InMemoryControlEventOutbox outbox = new InMemoryControlEventOutbox();
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        when(dispatcher.dispatch(any(ControlNotificationReq.class))).thenReturn(true);

        UserConversation conversation = privateConversation("s:u1:u2", "u2");
        when(conversationService.getConversation("u1", "s:u1:u2")).thenReturn(conversation);
        when(stateStore.getUserMaxSeq("u1", "s:u1:u2")).thenReturn(10L);
        when(stateStore.getUserReadSeq("u1", "s:u1:u2")).thenReturn(3L, 10L, 10L);
        when(stateStore.advanceReadState("u1", "s:u1:u2", 10L, 3L, 10L))
                .thenReturn(new ConversationStateStore.ReadState(10L, 0, true));
        when(stateStore.advanceReadState("u1", "s:u1:u2", 10L, 10L, 10L))
                .thenReturn(new ConversationStateStore.ReadState(10L, 0, false));

        outbox.failNext.set(true);
        ReadStateServiceImpl service = createService(
                conversationService,
                mock(UserConversationSyncPointRepository.class), stateStore, writer,
                versionLogRepo, outbox, null, new ObjectMapper(), dispatcher, null);

        // 第 1 次：version-log 成功，但 outbox 写失败 -> 必须上抛异常，不能吞错返回假成功。
        assertThrows(IllegalStateException.class, () -> service.acknowledge("u1", "s:u1:u2", 10L));
        assertEquals(1, versionLogRepo.byKey.size());
        assertEquals(1L, versionLogRepo.versionSeq.get());
        assertEquals(0, outbox.byId.size());

        // 第 2 次重试：复用已有 version-log（版本号不递增），补齐 outbox 并投递成功。
        ReadSeqUpdate repaired = service.acknowledge("u1", "s:u1:u2", 10L);
        assertEquals(10L, repaired.getReadSeq());
        assertEquals(1L, versionLogRepo.versionSeq.get(), "重复补齐不得递增版本号");
        assertEquals(1, outbox.byId.size());
        assertEquals(ControlEventDeliveryStateEnum.DELIVERED, outbox.byId.get("read:u1:s:u1:u2:10").getDeliveryState());

        // 第 3 次重复 ACK：outbox 已为 DELIVERED，不再重复在线推送也不新增记录。
        service.acknowledge("u1", "s:u1:u2", 10L);
        assertEquals(1L, versionLogRepo.versionSeq.get());
        assertEquals(1, outbox.byId.size());
        verify(dispatcher, times(2)).dispatch(any(ControlNotificationReq.class));
    }

    @Test
    void onlineDispatchFailureShouldKeepOutboxPendingForSchedulerAndCursorRecovery() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ReadSeqPersistenceWriter writer = mock(ReadSeqPersistenceWriter.class);
        InMemoryIdempotentVersionLogRepo versionLogRepo = new InMemoryIdempotentVersionLogRepo();
        InMemoryControlEventOutbox outbox = new InMemoryControlEventOutbox();
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        AtomicInteger dispatchCalls = new AtomicInteger();
        when(dispatcher.dispatch(any(ControlNotificationReq.class))).thenAnswer(inv -> {
            // 首次在线通知失败（如网关短断或对端离线），后续恢复。
            return dispatchCalls.incrementAndGet() > 2;
        });

        UserConversation conversation = privateConversation("s:u1:u2", "u2");
        when(conversationService.getConversation("u1", "s:u1:u2")).thenReturn(conversation);
        when(stateStore.getUserMaxSeq("u1", "s:u1:u2")).thenReturn(10L);
        when(stateStore.getUserReadSeq("u1", "s:u1:u2")).thenReturn(3L, 10L);
        when(stateStore.advanceReadState("u1", "s:u1:u2", 10L, 3L, 10L))
                .thenReturn(new ConversationStateStore.ReadState(10L, 0, true));
        when(stateStore.advanceReadState("u1", "s:u1:u2", 10L, 10L, 10L))
                .thenReturn(new ConversationStateStore.ReadState(10L, 0, false));

        ReadStateServiceImpl service = createService(
                conversationService,
                mock(UserConversationSyncPointRepository.class), stateStore, writer,
                versionLogRepo, outbox, null, new ObjectMapper(), dispatcher, null);

        // 在线通知失败时，outbox 已落盘，ACK 正常返回且事件保留 PENDING（可被调度器/游标拉取恢复）。
        ReadSeqUpdate first = service.acknowledge("u1", "s:u1:u2", 10L);
        assertTrue(first.isChanged());
        ConversationControlEvent stored = outbox.byId.get("read:u1:s:u1:u2:10");
        assertEquals(ControlEventDeliveryStateEnum.PENDING, stored.getDeliveryState());
        assertEquals(1, outbox.findAfter("u2", 0L, 10).size());

        // 相同 ACK 重试在通知恢复后可将其收敛为 DELIVERED，且保持稳定 eventId 与 cursor 不重复。
        service.acknowledge("u1", "s:u1:u2", 10L);
        assertEquals(ControlEventDeliveryStateEnum.DELIVERED, stored.getDeliveryState());
        assertEquals(1, outbox.byId.size());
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
        when(stateStore.getUserMaxSeq("u1", "g:crew")).thenReturn(10L);

        ConversationVisibilityResolver resolver = new ConversationVisibilityResolver(
                stateStore, mock(UserConversationSyncPointRepository.class),
                groupRepository, groupMemberRepository, epochRepository);
        ReadStateServiceImpl service = new ReadStateServiceImpl(
                conversationService, stateStore, writer, null, resolver, null);

        assertNull(service.acknowledge("u1", "g:crew", 10L));
        verify(conversationService, never()).getConversation(any(), any());
        verify(stateStore, never()).advanceReadWithinHotMax(any(), any(), any(Long.class), any(Boolean.class));
        verify(writer, never()).enqueue(any(), any(), any(Long.class));
    }

    @Test
    void groupHotReadShouldSkipConversationDetailAndUseSingleRttAdvance() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ReadSeqPersistenceWriter writer = mock(ReadSeqPersistenceWriter.class);
        ConversationVersionLogRepository versionLogRepository = mock(ConversationVersionLogRepository.class);
        when(stateStore.advanceReadWithinHotMax("u1", "g:crew", 10L, true))
                .thenReturn(new ConversationStateStore.HotReadAdvanceResult(
                        new ConversationStateStore.ReadState(10L, 0, true), 10L));

        ReadStateServiceImpl service = createService(conversationService,
                mock(UserConversationSyncPointRepository.class),
                stateStore, writer, versionLogRepository);

        ReadSeqUpdate result = service.acknowledge("u1", "g:crew", 10L);

        assertTrue(result.isChanged());
        assertEquals(10L, result.getReadSeq());
        assertEquals(List.of("u1"), result.getNotifyUserIds());
        verify(conversationService, never()).getConversation(any(), any());
        verify(stateStore).advanceReadWithinHotMax("u1", "g:crew", 10L, true);
        verify(stateStore, never()).getUserMaxSeq(any(), any());
        verify(stateStore, never()).getUserReadSeq(any(), any());
        verify(writer).enqueue("u1", "g:crew", 10L);
        verify(versionLogRepository).appendIdempotent(
                "u1", "g:crew", ConversationVersionOperation.READ_STATE_UPDATED, "read:u1:g:crew:10");
    }

    @Test
    void acknowledgeShouldOffloadDeliveredMarkerToBatchWriterWhenAvailable() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ReadSeqPersistenceWriter writer = mock(ReadSeqPersistenceWriter.class);
        InMemoryIdempotentVersionLogRepo versionLogRepo = new InMemoryIdempotentVersionLogRepo();
        InMemoryControlEventOutbox outbox = new InMemoryControlEventOutbox();
        ControlEventDeliveredBatchWriter deliveredBatchWriter = mock(ControlEventDeliveredBatchWriter.class);
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        when(dispatcher.dispatch(any(ControlNotificationReq.class))).thenReturn(true);

        UserConversation conversation = privateConversation("s:u1:u2", "u2");
        when(conversationService.getConversation("u1", "s:u1:u2")).thenReturn(conversation);
        when(stateStore.getUserMaxSeq("u1", "s:u1:u2")).thenReturn(10L);
        when(stateStore.getUserReadSeq("u1", "s:u1:u2")).thenReturn(3L);
        when(stateStore.advanceReadState("u1", "s:u1:u2", 10L, 3L, 10L))
                .thenReturn(new ConversationStateStore.ReadState(10L, 0, true));

        ReadStateServiceImpl service = createService(
                conversationService,
                mock(UserConversationSyncPointRepository.class), stateStore, writer,
                versionLogRepo, outbox, deliveredBatchWriter, new ObjectMapper(), dispatcher, null);

        service.acknowledge("u1", "s:u1:u2", 10L);

        verify(deliveredBatchWriter).enqueue("read:u1:s:u1:u2:10");
        assertEquals(ControlEventDeliveryStateEnum.PENDING, outbox.byId.get("read:u1:s:u1:u2:10").getDeliveryState());
    }

    private static ReadStateServiceImpl createService(
            ConversationService conversationService,
            UserConversationSyncPointRepository syncPointRepository,
            ConversationStateStore stateStore,
            ReadSeqPersistenceWriter writer,
            ConversationVersionLogRepository versionLogRepository) {
        return createService(conversationService, syncPointRepository, stateStore, writer,
                versionLogRepository, null, null, null, null, null);
    }

    private static ReadStateServiceImpl createService(
            ConversationService conversationService,
            UserConversationSyncPointRepository syncPointRepository,
            ConversationStateStore stateStore,
            ReadSeqPersistenceWriter writer,
            ConversationVersionLogRepository versionLogRepository,
            ConversationControlEventRepository controlEventRepository,
            ControlEventDeliveredBatchWriter deliveredBatchWriter,
            ObjectMapper objectMapper,
            ControlNotificationDispatcher dispatcher,
            MessageHistoryQueryService historyQueryService) {
        ReadStateAsyncEventWriter eventWriter = ReadStateAsyncEventWriter.directForTest(
                versionLogRepository, controlEventRepository, deliveredBatchWriter, objectMapper, dispatcher);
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

    private static UserConversation privateConversation(String conversationId, String targetId) {
        UserConversation conversation = new UserConversation();
        conversation.setConversationId(conversationId);
        conversation.setChatType(ChatType.PRIVATE.getCode());
        conversation.setTargetId(targetId);
        return conversation;
    }

    private static final class InMemoryIdempotentVersionLogRepo implements ConversationVersionLogRepository {
        final AtomicBoolean failNext = new AtomicBoolean(false);
        final AtomicLong versionSeq = new AtomicLong();
        final Map<String, ConversationVersionLog> byKey = new LinkedHashMap<>();

        @Override
        public ConversationVersionLog append(String ownerUserId, String conversationId, ConversationVersionOperation operation) {
            return appendIdempotent(ownerUserId, conversationId, operation, null);
        }

        @Override
        public void appendBatch(List<VersionLogEntry> entries) {
            if (entries == null) {
                return;
            }
            for (VersionLogEntry entry : entries) {
                if (entry != null) {
                    append(entry.ownerUserId(), entry.conversationId(), entry.operation());
                }
            }
        }

        @Override
        public ConversationVersionLog appendIdempotent(
                String ownerUserId, String conversationId,
                ConversationVersionOperation operation, String idempotencyKey) {
            if (failNext.getAndSet(false)) {
                throw new IllegalStateException("simulated version-log failure");
            }
            if (idempotencyKey != null && byKey.containsKey(idempotencyKey)) {
                return byKey.get(idempotencyKey);
            }
            ConversationVersionLog log = new ConversationVersionLog();
            log.setOwnerUserId(ownerUserId);
            log.setConversationId(conversationId);
            log.setOperation(operation);
            log.setVersionId("epoch-1");
            log.setVersion(versionSeq.incrementAndGet());
            if (idempotencyKey != null) {
                byKey.put(idempotencyKey, log);
            }
            return log;
        }

        @Override
        public Optional<ConversationVersionLog> findLatest(String ownerUserId) {
            return Optional.empty();
        }

        @Override
        public Optional<ConversationVersionLog> findEarliest(String ownerUserId, String versionId) {
            return Optional.empty();
        }

        @Override
        public List<ConversationVersionLog> findAfter(String ownerUserId, String versionId, long version, int limit) {
            return List.of();
        }
    }

    private static final class InMemoryControlEventOutbox implements ConversationControlEventRepository {
        final AtomicBoolean failNext = new AtomicBoolean(false);
        final AtomicLong cursorSeq = new AtomicLong();
        final Map<String, ConversationControlEvent> byId = new LinkedHashMap<>();

        @Override
        public ConversationControlEvent append(ConversationControlEvent event) {
            return appendPartitioned(event).get(0);
        }

        @Override
        public List<ConversationControlEvent> appendPartitioned(ConversationControlEvent event) {
            if (failNext.getAndSet(false)) {
                throw new IllegalStateException("simulated outbox failure");
            }
            ConversationControlEvent existing = byId.get(event.getEventId());
            if (existing != null) {
                return List.of(existing);
            }
            ConversationControlEvent stored = new ConversationControlEvent();
            stored.setEventId(event.getEventId());
            stored.setCursor(cursorSeq.incrementAndGet());
            stored.setConversationId(event.getConversationId());
            stored.setType(event.getType());
            stored.setTargetUserIds(List.copyOf(event.getTargetUserIds()));
            stored.setPayload(event.getPayload());
            stored.setDeliveryState(ControlEventDeliveryStateEnum.PENDING);
            stored.setExpiresAt(event.getExpiresAt());
            byId.put(stored.getEventId(), stored);
            return List.of(stored);
        }

        @Override
        public List<ConversationControlEvent> findAfter(String targetUserId, long cursor, int limit) {
            return byId.values().stream()
                    .filter(e -> e.getTargetUserIds().contains(targetUserId) && e.getCursor() > cursor)
                    .toList();
        }

        @Override
        public List<ConversationControlEvent> findClaimable(int limit) {
            return List.of();
        }

        @Override
        public Optional<ConversationControlEvent> claim(String eventId, long claimLeaseMillis) {
            return Optional.empty();
        }

        @Override
        public boolean markDelivered(String eventId, String claimToken) {
            return false;
        }

        @Override
        public boolean markDeliveredDirectly(String eventId) {
            ConversationControlEvent event = byId.get(eventId);
            if (event == null || event.getDeliveryState() != ControlEventDeliveryStateEnum.PENDING) {
                return false;
            }
            event.setDeliveryState(ControlEventDeliveryStateEnum.DELIVERED);
            return true;
        }
    }
}
