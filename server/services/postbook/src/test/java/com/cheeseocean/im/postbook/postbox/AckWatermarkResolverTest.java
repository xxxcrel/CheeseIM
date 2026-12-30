package com.cheeseocean.im.postbook.postbox;

import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.GroupMemberEpoch;
import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.GroupStatusEnum;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.store.delivery.DeliveryStateStore;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 送达/已读确认水位解析：热水位零 sync_point 查询，冷启动回退，群成员 fail-closed。 */
class AckWatermarkResolverTest {

    private final ConversationStateStore state = mock(ConversationStateStore.class);
    private final UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
    private final GroupRepository groups = mock(GroupRepository.class);
    private final GroupMemberRepository members = mock(GroupMemberRepository.class);
    private final GroupMemberEpochRepository epochs = mock(GroupMemberEpochRepository.class);
    private final MessageHistoryQueryService history = mock(MessageHistoryQueryService.class);
    private final ConversationVisibilityResolver resolver =
            new ConversationVisibilityResolver(state, syncPoints, groups, members, epochs);

    @Test
    void warmDirectChatShouldSkipSyncPointQueries() {
        when(state.getConversationPublished("s:u1:u2"))
                .thenReturn(new ConversationStateStore.PublishedProgress(9L, 0L));
        when(state.getUserReadSeq("u1", "s:u1:u2")).thenReturn(4L);

        ConversationVisibilityResolver.AckWatermark mark =
                resolver.resolveAckWatermark("u1", "s:u1:u2", history, true);

        assertTrue(mark.authorized());
        assertFalse(mark.superGroup());
        assertEquals(9L, mark.publishedMaxSeq());
        assertEquals(4L, mark.knownReadSeq());
        verify(syncPoints).getReadSeq("u1", "s:u1:u2");
        verify(syncPoints, never()).findByIds(any(), any());
    }

    @Test
    void coldDirectChatShouldFallbackToPersistedHistory() {
        when(history.findMaxPersistedSeq("s:u1:u2", null)).thenReturn(7L);

        ConversationVisibilityResolver.AckWatermark mark =
                resolver.resolveAckWatermark("u1", "s:u1:u2", history, false);

        assertTrue(mark.authorized());
        assertEquals(7L, mark.publishedMaxSeq());
        assertEquals(0L, mark.knownReadSeq());
        verifyNoInteractions(syncPoints);
    }

    @Test
    void warmNormalGroupShouldSkipSyncPointQueries() {
        Group group = group("crew", GroupTypeEnum.NORMAL_GROUP);
        when(groups.findById("crew")).thenReturn(Optional.of(group));
        when(epochs.findForUser("u1", List.of("crew"))).thenReturn(List.of(openEpoch("crew", "u1")));
        when(state.getConversationPublished("g:crew"))
                .thenReturn(new ConversationStateStore.PublishedProgress(20L, 1L));

        ConversationVisibilityResolver.AckWatermark mark =
                resolver.resolveAckWatermark("u1", "g:crew", history, false);

        assertTrue(mark.authorized());
        assertFalse(mark.superGroup());
        assertEquals(20L, mark.publishedMaxSeq());
        verifyNoInteractions(syncPoints);
    }

    @Test
    void warmSuperGroupShouldUsePublishedProgressWithoutSyncPoint() {
        when(groups.findById("sg")).thenReturn(Optional.of(group("sg", GroupTypeEnum.SUPER_GROUP)));
        when(epochs.findForUser("u1", List.of("sg"))).thenReturn(List.of(openEpoch("sg", "u1")));
        when(state.getConversationPublished("g:sg"))
                .thenReturn(new ConversationStateStore.PublishedProgress(33L, 1L));
        when(state.getUserReadSeq("u1", "g:sg")).thenReturn(5L);

        ConversationVisibilityResolver.AckWatermark mark =
                resolver.resolveAckWatermark("u1", "g:sg", history, true);

        assertTrue(mark.authorized());
        assertTrue(mark.superGroup());
        assertEquals(33L, mark.publishedMaxSeq());
        assertEquals(5L, mark.knownReadSeq());
        verify(syncPoints).getReadSeq("u1", "g:sg");
        verify(syncPoints, never()).findByIds(any(), any());
    }

    @Test
    void coldSuperGroupShouldFallbackToPersistedHistory() {
        when(groups.findById("sg")).thenReturn(Optional.of(group("sg", GroupTypeEnum.SUPER_GROUP)));
        when(epochs.findForUser("u1", List.of("sg"))).thenReturn(List.of(openEpoch("sg", "u1")));
        when(history.findMaxPersistedSeq(any(), any())).thenReturn(41L);

        ConversationVisibilityResolver.AckWatermark mark =
                resolver.resolveAckWatermark("u1", "g:sg", history, false);

        assertTrue(mark.authorized());
        assertEquals(41L, mark.publishedMaxSeq());
        verifyNoInteractions(syncPoints);
    }

    @Test
    void groupWithoutOpenEpochShouldFailClosedEvenWhenRedisIsWarm() {
        when(groups.findById("crew")).thenReturn(Optional.of(group("crew", GroupTypeEnum.NORMAL_GROUP)));
        GroupMemberEpoch closed = openEpoch("crew", "u1");
        closed.setLeftVersionExclusive(5L);
        when(epochs.findForUser("u1", List.of("crew"))).thenReturn(List.of(closed));
        when(state.getConversationPublished("g:crew"))
                .thenReturn(new ConversationStateStore.PublishedProgress(20L, 1L));

        ConversationVisibilityResolver.AckWatermark mark =
                resolver.resolveAckWatermark("u1", "g:crew", history, true);

        assertFalse(mark.authorized());
        assertEquals(0L, mark.publishedMaxSeq());
        verifyNoInteractions(syncPoints);
    }

    @Test
    void warmDeliveryAcknowledgeShouldNotQuerySyncPoints() {
        ConversationService conversations = mock(ConversationService.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        UserConversation conversation = new UserConversation();
        conversation.setConversationId("s:u1:u2");
        conversation.setChatType(ChatType.PRIVATE.getCode());
        when(conversations.getConversation("u2", "s:u1:u2")).thenReturn(conversation);
        when(state.getConversationPublished("s:u1:u2"))
                .thenReturn(new ConversationStateStore.PublishedProgress(12L, 0L));
        when(deliveryState.advanceIfPresent("u2", "s:u1:u2", 12L))
                .thenReturn(null);
        when(deliveryState.advanceFromPersisted("u2", "s:u1:u2", 12L, 0L))
                .thenReturn(new DeliveryStateStore.AdvanceResult(12L, true, false));
        DeliveryStateServiceImpl service = new DeliveryStateServiceImpl(
                deliveryState, syncPoints,
                mock(DeliverySeqPersistenceWriter.class), null,
                ConversationVisibilityResolver.basic(state, syncPoints));

        assertEquals(12L, service.acknowledge("u2", "ios-1", "s:u1:u2", 99L, "op").getDeliveredSeq());
        verify(syncPoints).getDeliveredSeq("u2", "s:u1:u2");
    }

    @Test
    void warmReadAcknowledgeShouldNotQuerySyncPoints() {
        ConversationService conversations = mock(ConversationService.class);
        UserConversation conversation = new UserConversation();
        conversation.setConversationId("s:u1:u2");
        conversation.setChatType(ChatType.PRIVATE.getCode());
        conversation.setTargetId("u2");
        when(conversations.getConversation("u1", "s:u1:u2")).thenReturn(conversation);
        when(state.getConversationPublished("s:u1:u2"))
                .thenReturn(new ConversationStateStore.PublishedProgress(10L, 0L));
        when(state.advanceReadSeqIfPresent("u1", "s:u1:u2", 99L, 10L))
                .thenReturn(new ConversationStateStore.ReadState(10L, 0, true));
        ReadStateServiceImpl service = new ReadStateServiceImpl(
                conversations, state, mock(ReadSeqPersistenceWriter.class), null,
                ConversationVisibilityResolver.basic(state, syncPoints), null);

        assertEquals(10L, service.acknowledge("u1", "s:u1:u2", 99L).getReadSeq());
        verify(state, never()).getUserReadSeq("u1", "s:u1:u2");
        verifyNoInteractions(syncPoints);
    }

    @Test
    void coldReadAcknowledgeShouldFallbackToPersistedMaxAndReadSeq() {
        ConversationService conversations = mock(ConversationService.class);
        UserConversation conversation = new UserConversation();
        conversation.setConversationId("s:u1:u2");
        conversation.setChatType(ChatType.PRIVATE.getCode());
        conversation.setTargetId("u2");
        when(conversations.getConversation("u1", "s:u1:u2")).thenReturn(conversation);
        when(history.findMaxPersistedSeq("s:u1:u2", null)).thenReturn(15L);
        when(syncPoints.getReadSeq("u1", "s:u1:u2")).thenReturn(2L);
        when(state.advanceReadSeqOnly("u1", "s:u1:u2", 99L, 2L, 15L))
                .thenReturn(new ConversationStateStore.ReadState(15L, 0, true));
        ReadStateServiceImpl service = new ReadStateServiceImpl(
                conversations, state, mock(ReadSeqPersistenceWriter.class), null,
                ConversationVisibilityResolver.basic(state, syncPoints), history);

        assertEquals(15L, service.acknowledge("u1", "s:u1:u2", 99L).getReadSeq());
        verify(state).advanceReadSeqOnly("u1", "s:u1:u2", 99L, 2L, 15L);
    }

    @Test
    void deliveryAndReadAcknowledgeShouldFailClosedForUnauthorizedGroupMember() {
        ConversationService conversations = mock(ConversationService.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        UserConversation conversation = new UserConversation();
        conversation.setConversationId("g:crew");
        conversation.setChatType(ChatType.GROUP.getCode());
        conversation.setTargetId("crew");
        when(conversations.getConversation("u1", "g:crew")).thenReturn(conversation);
        when(groups.findById("crew")).thenReturn(Optional.of(group("crew", GroupTypeEnum.NORMAL_GROUP)));
        when(epochs.findForUser("u1", List.of("crew"))).thenReturn(List.of());
        when(state.getConversationPublished("g:crew"))
                .thenReturn(new ConversationStateStore.PublishedProgress(20L, 1L));

        DeliveryStateServiceImpl deliveryService = new DeliveryStateServiceImpl(
                deliveryState, syncPoints,
                mock(DeliverySeqPersistenceWriter.class), null,
                resolver, history);
        ReadStateServiceImpl readService = new ReadStateServiceImpl(
                conversations, state, mock(ReadSeqPersistenceWriter.class), null,
                resolver, history);

        assertNull(deliveryService.acknowledge("u1", "ios-1", "g:crew", 20L, "op-unauth"));
        assertNull(readService.acknowledge("u1", "g:crew", 20L));
        verifyNoInteractions(deliveryState, syncPoints);
    }

    @Test
    void groupReadRequiresActiveGroupAndVerifiableEpochEvenWithHotState() {
        Group group = group("crew", GroupTypeEnum.NORMAL_GROUP);
        when(epochs.findForUser("u1", List.of("crew"))).thenReturn(List.of(openEpoch("crew", "u1")));
        assertFalse(resolver.resolveGroupReadAccess("u1", "g:crew").authorized());
        when(groups.findById("crew")).thenReturn(Optional.of(group));
        for (GroupStatusEnum status : List.of(GroupStatusEnum.DISBANDED, GroupStatusEnum.BANNED)) {
            group.setStatus(status);
            assertFalse(resolver.resolveGroupReadAccess("u1", "g:crew").authorized());
        }
        group.setStatus(GroupStatusEnum.NORMAL);
        assertTrue(resolver.resolveGroupReadAccess("u1", "g:crew").authorized());
        ConversationVisibilityResolver missingEpochs =
                new ConversationVisibilityResolver(state, syncPoints, groups, members, (GroupMemberEpochRepository) null);
        assertFalse(missingEpochs.resolveGroupReadAccess("u1", "g:crew").authorized());
        verifyNoInteractions(state, syncPoints);
    }

    @Test
    void groupReadWithMissingHotReadShouldRestorePersistedFloorBeforeOldAck() {
        when(groups.findById("crew")).thenReturn(Optional.of(group("crew", GroupTypeEnum.NORMAL_GROUP)));
        when(epochs.findForUser("u1", List.of("crew"))).thenReturn(List.of(openEpoch("crew", "u1")));
        when(state.getConversationPublished("g:crew"))
                .thenReturn(new ConversationStateStore.PublishedProgress(101L, 1L));
        when(syncPoints.getReadSeq("u1", "g:crew")).thenReturn(90L);
        when(state.advanceReadSeqOnly("u1", "g:crew", 40L, 90L, 101L))
                .thenReturn(new ConversationStateStore.ReadState(90L, 0, false));
        ReadStateServiceImpl service = new ReadStateServiceImpl(mock(ConversationService.class),
                state, mock(ReadSeqPersistenceWriter.class), null, resolver, history);
        assertEquals(90L, service.acknowledge("u1", "g:crew", 40L).getReadSeq());
        verify(state).advanceReadSeqOnly("u1", "g:crew", 40L, 90L, 101L);
    }

    @Test
    void resolveGroupReadAccessShouldFailClosedWhenNoOpenEpoch() {
        when(groups.findById("crew")).thenReturn(Optional.of(group("crew", GroupTypeEnum.NORMAL_GROUP)));
        when(epochs.findForUser("u1", List.of("crew"))).thenReturn(List.of());

        ConversationVisibilityResolver.GroupReadAccess access =
                resolver.resolveGroupReadAccess("u1", "g:crew");

        assertFalse(access.authorized());
        assertFalse(access.superGroup());
        verifyNoInteractions(syncPoints);
    }

    @Test
    void nonPrivateDeliveryAcknowledgeShouldReturnNullWithZeroStoreWriterNotificationAndDbCalls() {
        ConversationService conversations = mock(ConversationService.class);
        DeliveryStateStore deliveryState = mock(DeliveryStateStore.class);
        DeliverySeqPersistenceWriter writer = mock(DeliverySeqPersistenceWriter.class);
        DeliveryNotificationBatchDispatcher batchDispatcher = mock(DeliveryNotificationBatchDispatcher.class);

        DeliveryStateServiceImpl deliveryService = new DeliveryStateServiceImpl(
                deliveryState, syncPoints,
                writer, batchDispatcher, resolver, history);

        assertNull(deliveryService.acknowledge("u1", "ios-1", "g:crew", 20L, "op-g"));
        assertNull(deliveryService.acknowledge("u1", "ios-1", "g:sg", 33L, "op-sg"));
        assertNull(deliveryService.acknowledge("u1", "ios-1", "n:u1", 10L, "op-n"));
        assertNull(deliveryService.acknowledge("u1", "ios-1", "ng:sg", 15L, "op-ng"));

        verifyNoInteractions(conversations, deliveryState, writer, batchDispatcher,
                state, syncPoints, groups, members, epochs, history);
    }

    private static Group group(String id, GroupTypeEnum type) {
        Group group = new Group();
        group.setGroupId(id);
        group.setStatus(GroupStatusEnum.NORMAL);
        group.setGroupType(type);
        return group;
    }

    private static GroupMemberEpoch openEpoch(String groupId, String userId) {
        GroupMemberEpoch epoch = new GroupMemberEpoch();
        epoch.setGroupId(groupId);
        epoch.setUserId(userId);
        epoch.setJoinedVersion(1L);
        epoch.setLeftVersionExclusive(Long.MAX_VALUE);
        return epoch;
    }
}
