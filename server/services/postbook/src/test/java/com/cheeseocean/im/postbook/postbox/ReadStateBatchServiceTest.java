package com.cheeseocean.im.postbook.postbox;

import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.GroupMemberEpoch;
import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import com.cheeseocean.im.common.api.dto.conversation.MemberVersionRange;
import com.cheeseocean.im.common.api.dto.conversation.ReadAckCommand;
import com.cheeseocean.im.common.api.dto.conversation.ReadSeqUpdate;
import com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest;
import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.GroupStatusEnum;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link ReadStateServiceImpl#acknowledgeBatch(List)} 批量已读确认单测。
 *
 * @author xxxcrel
 */
class ReadStateBatchServiceTest {

    @Test
    @SuppressWarnings("unchecked")
    void acknowledgeBatchMixedPrivateGroupAndInvalidShouldSeparateHotReadsAndPreservePositionalResults() {
        ConversationService conversationService = mock(ConversationService.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ReadSeqPersistenceWriter writer = mock(ReadSeqPersistenceWriter.class);
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        GroupRepository groups = mock(GroupRepository.class);
        GroupMemberRepository members = mock(GroupMemberRepository.class);
        GroupMemberEpochRepository epochs = mock(GroupMemberEpochRepository.class);
        when(dispatcher.dispatchBatch(anyList())).thenReturn(List.of(true, true));

        Group crew = group("crew", GroupTypeEnum.NORMAL_GROUP, 3L);
        when(groups.findById("crew")).thenReturn(Optional.of(crew));
        when(epochs.findForUser("u1", List.of("crew"))).thenReturn(List.of(epoch("crew", "u1", 1L, Long.MAX_VALUE)));
        when(epochs.findForUser("u2", List.of("crew"))).thenReturn(List.of(epoch("crew", "u2", 1L, 2L)));

        // 单聊 s: 只走 getConversationMaxSeqBatch；群聊 g: 走 getConversationPublishedBatch。
        when(stateStore.getConversationMaxSeqBatch(List.of("s:u1:u2")))
                .thenReturn(Map.of("s:u1:u2", 50L));
        when(stateStore.getConversationPublishedBatch(List.of("g:crew")))
                .thenReturn(Map.of("g:crew", new ConversationStateStore.PublishedProgress(20L, 3L)));
        when(stateStore.advanceReadSeqIfPresentBatch(List.of(
                new ConversationStateStore.ReadAdvanceIfPresentInput("u1", "s:u1:u2", 60L, 50L),
                new ConversationStateStore.ReadAdvanceIfPresentInput("u1", "g:crew", 20L, 20L))))
                .thenReturn(List.of(
                        new ConversationStateStore.ReadState(50L, 0, true),
                        new ConversationStateStore.ReadState(20L, 0, true)));

        // 非 s:/g: 走单条回退。
        UserConversation notif = new UserConversation();
        notif.setConversationId("n:u1");
        notif.setChatType(ChatType.NOTIFICATION.getCode());
        when(conversationService.getConversation("u1", "n:u1")).thenReturn(notif);
        when(stateStore.getConversationPublished("n:u1"))
                .thenReturn(new ConversationStateStore.PublishedProgress(5L, 0L));
        when(stateStore.advanceReadSeqIfPresent("u1", "n:u1", 5L, 5L))
                .thenReturn(new ConversationStateStore.ReadState(5L, 0, true));

        ConversationVisibilityResolver resolver =
                new ConversationVisibilityResolver(stateStore, syncPoints, groups, members, epochs);
        ReadStateServiceImpl service = new ReadStateServiceImpl(
                conversationService, stateStore, writer,
                ReadStateAsyncEventWriter.directForTest(dispatcher), resolver, null);

        List<ReadSeqUpdate> results = service.acknowledgeBatch(Arrays.asList(
                new ReadAckCommand("u1", "s:u1:u2", 0L),
                new ReadAckCommand("u1", "s:u1:u2", 60L),
                new ReadAckCommand("u1", "g:crew", 20L),
                new ReadAckCommand("u9", "s:u1:u2", 10L),
                new ReadAckCommand("u2", "g:crew", 20L),
                new ReadAckCommand("u1", "n:u1", 5L)));

        assertEquals(6, results.size());
        assertNull(results.get(0));

        assertNotNull(results.get(1));
        assertEquals(50L, results.get(1).getReadSeq());
        assertTrue(results.get(1).isChanged());
        assertEquals(List.of("u1", "u2"), results.get(1).getNotifyUserIds());

        assertNotNull(results.get(2));
        assertEquals(20L, results.get(2).getReadSeq());
        assertTrue(results.get(2).isChanged());
        assertEquals(List.of("u1"), results.get(2).getNotifyUserIds());

        assertNull(results.get(3));
        assertNull(results.get(4));

        assertNotNull(results.get(5));
        assertEquals(5L, results.get(5).getReadSeq());
        assertTrue(results.get(5).isChanged());

        verify(stateStore, times(1)).getConversationMaxSeqBatch(List.of("s:u1:u2"));
        verify(stateStore, times(1)).getConversationPublishedBatch(List.of("g:crew"));
        verify(stateStore, never()).getConversationPublished("s:u1:u2");
        verify(stateStore, never()).advanceReadSeqOnlyBatch(anyList());
        verifyNoInteractions(syncPoints);

        verify(writer).enqueue("u1", "s:u1:u2", 50L);
        verify(writer).enqueue("u1", "g:crew", 20L);
        verify(writer).enqueue("u1", "n:u1", 5L);

        ArgumentCaptor<List<ControlNotificationReq>> captor = ArgumentCaptor.forClass(List.class);
        verify(dispatcher, times(3)).dispatchBatch(captor.capture());
    }

    @Test
    void acknowledgeBatchGroupVersionRangeMismatchAndColdSameGroupDifferentRangesShouldNotCollide() {
        ConversationService conversationService = mock(ConversationService.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ReadSeqPersistenceWriter writer = mock(ReadSeqPersistenceWriter.class);
        GroupRepository groups = mock(GroupRepository.class);
        GroupMemberRepository members = mock(GroupMemberRepository.class);
        GroupMemberEpochRepository epochs = mock(GroupMemberEpochRepository.class);
        MessageHistoryQueryService history = mock(MessageHistoryQueryService.class);

        Group crew = group("crew", GroupTypeEnum.SUPER_GROUP, 6L);
        Group disbanded = group("gone", GroupTypeEnum.NORMAL_GROUP, 2L);
        disbanded.setStatus(GroupStatusEnum.DISBANDED);
        Group empty = group("empty", GroupTypeEnum.NORMAL_GROUP, 1L);
        when(groups.findByIds(anyList())).thenReturn(List.of(crew, disbanded, empty));

        // u1 覆盖 version 5（热命中）；u2 与 u3 在同一群 crew 均错过 version 5 且持有不同区间，需分波次查历史无键冲突。
        when(epochs.findForUser("u1", List.of("crew")))
                .thenReturn(List.of(epoch("crew", "u1", 1L, Long.MAX_VALUE)));
        when(epochs.findForUser("u2", List.of("crew")))
                .thenReturn(List.of(
                        epoch("crew", "u2", 1L, 3L),
                        epoch("crew", "u2", 6L, Long.MAX_VALUE)));
        when(epochs.findForUser("u3", List.of("crew")))
                .thenReturn(List.of(
                        epoch("crew", "u3", 2L, 4L),
                        epoch("crew", "u3", 6L, Long.MAX_VALUE)));
        when(epochs.findForUser("u4", List.of("empty")))
                .thenReturn(List.of(epoch("empty", "u4", 1L, Long.MAX_VALUE)));

        when(stateStore.getConversationPublishedBatch(List.of("g:crew", "g:empty")))
                .thenReturn(Map.of("g:crew", new ConversationStateStore.PublishedProgress(100L, 5L)));

        List<MemberVersionRange> u2Ranges = List.of(
                new MemberVersionRange(1L, 3L),
                new MemberVersionRange(6L, 7L));
        List<MemberVersionRange> u3Ranges = List.of(
                new MemberVersionRange(2L, 4L),
                new MemberVersionRange(6L, 7L));
        List<MemberVersionRange> u4Ranges = List.of(new MemberVersionRange(1L, 2L));

        when(history.findMaxPersistedSeqBatch(anyList())).thenAnswer(inv -> {
            List<SeqRangeRequest> reqs = inv.getArgument(0);
            Map<String, Long> res = new LinkedHashMap<>();
            for (SeqRangeRequest req : reqs) {
                if ("g:crew".equals(req.getConversationId()) && u2Ranges.equals(req.getVisibleVersionRanges())) {
                    res.put("g:crew", 40L);
                } else if ("g:empty".equals(req.getConversationId()) && u4Ranges.equals(req.getVisibleVersionRanges())) {
                    res.put("g:empty", 0L);
                }
            }
            return res;
        });
        when(history.findMaxPersistedSeq("g:crew", u3Ranges)).thenReturn(65L);

        when(stateStore.advanceReadSeqIfPresentBatch(List.of(
                new ConversationStateStore.ReadAdvanceIfPresentInput("u1", "g:crew", 100L, 100L),
                new ConversationStateStore.ReadAdvanceIfPresentInput("u2", "g:crew", 90L, 40L),
                new ConversationStateStore.ReadAdvanceIfPresentInput("u3", "g:crew", 90L, 65L))))
                .thenReturn(List.of(
                        new ConversationStateStore.ReadState(100L, 0, true),
                        new ConversationStateStore.ReadState(40L, 0, true),
                        new ConversationStateStore.ReadState(65L, 0, true)));

        ConversationVisibilityResolver resolver =
                new ConversationVisibilityResolver(stateStore, syncPoints, groups, members, epochs);
        ReadStateServiceImpl service = new ReadStateServiceImpl(
                conversationService, stateStore, writer, null, resolver, history);

        List<ReadSeqUpdate> results = service.acknowledgeBatch(List.of(
                new ReadAckCommand("u1", "g:crew", 100L),
                new ReadAckCommand("u2", "g:crew", 90L),
                new ReadAckCommand("u3", "g:crew", 90L),
                new ReadAckCommand("u1", "g:gone", 10L),
                new ReadAckCommand("u4", "g:empty", 10L)));

        assertEquals(5, results.size());
        assertEquals(100L, results.get(0).getReadSeq());
        assertEquals(40L, results.get(1).getReadSeq());
        assertEquals(65L, results.get(2).getReadSeq());
        assertNull(results.get(3));
        assertNotNull(results.get(4));
        assertEquals(0L, results.get(4).getReadSeq());
        assertFalse(results.get(4).isChanged());
        assertTrue(results.get(4).getNotifyUserIds().isEmpty());

        verify(history, times(1)).findMaxPersistedSeqBatch(anyList());
        verify(history, times(1)).findMaxPersistedSeq("g:crew", u3Ranges);
        verify(writer).enqueue("u1", "g:crew", 100L);
        verify(writer).enqueue("u2", "g:crew", 40L);
        verify(writer).enqueue("u3", "g:crew", 65L);
        verify(writer, never()).enqueue("u4", "g:empty", 0L);
    }

    @Test
    void acknowledgeBatchColdMissShouldRecoverPersistedReadSeqViaFindByIdsAndAdvanceReadSeqOnlyBatch() {
        ConversationService conversationService = mock(ConversationService.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ReadSeqPersistenceWriter writer = mock(ReadSeqPersistenceWriter.class);
        GroupRepository groups = mock(GroupRepository.class);
        GroupMemberRepository members = mock(GroupMemberRepository.class);
        GroupMemberEpochRepository epochs = mock(GroupMemberEpochRepository.class);

        when(groups.findById("crew")).thenReturn(Optional.of(group("crew", GroupTypeEnum.NORMAL_GROUP, 1L)));
        when(epochs.findForUser("u1", List.of("crew"))).thenReturn(List.of(epoch("crew", "u1", 1L, Long.MAX_VALUE)));

        when(stateStore.getConversationMaxSeqBatch(List.of("s:u1:u3", "s:u1:u2")))
                .thenReturn(Map.of("s:u1:u3", 50L, "s:u1:u2", 80L));
        when(stateStore.getConversationPublishedBatch(List.of("g:crew")))
                .thenReturn(Map.of("g:crew", new ConversationStateStore.PublishedProgress(100L, 1L)));

        when(stateStore.advanceReadSeqIfPresentBatch(List.of(
                new ConversationStateStore.ReadAdvanceIfPresentInput("u1", "s:u1:u3", 50L, 50L),
                new ConversationStateStore.ReadAdvanceIfPresentInput("u1", "s:u1:u2", 70L, 80L),
                new ConversationStateStore.ReadAdvanceIfPresentInput("u1", "g:crew", 40L, 100L),
                new ConversationStateStore.ReadAdvanceIfPresentInput("u2", "s:u1:u2", 80L, 80L))))
                .thenReturn(Arrays.asList(
                        new ConversationStateStore.ReadState(50L, 0, true),
                        null,
                        null,
                        null));

        when(syncPoints.findByIds("u1", List.of("s:u1:u2", "g:crew"))).thenReturn(List.of(
                syncPoint("u1", "s:u1:u2", 60L),
                syncPoint("u1", "g:crew", 90L)));
        when(syncPoints.findByIds("u2", List.of("s:u1:u2"))).thenReturn(List.of());

        when(stateStore.advanceReadSeqOnlyBatch(List.of(
                new ConversationStateStore.ReadAdvanceOnlyInput("u1", "s:u1:u2", 70L, 60L, 80L),
                new ConversationStateStore.ReadAdvanceOnlyInput("u1", "g:crew", 40L, 90L, 100L),
                new ConversationStateStore.ReadAdvanceOnlyInput("u2", "s:u1:u2", 80L, 0L, 80L))))
                .thenReturn(List.of(
                        new ConversationStateStore.ReadState(70L, 10, true),
                        new ConversationStateStore.ReadState(90L, 10, false),
                        new ConversationStateStore.ReadState(80L, 0, true)));

        ConversationVisibilityResolver resolver =
                new ConversationVisibilityResolver(stateStore, syncPoints, groups, members, epochs);
        ReadStateServiceImpl service = new ReadStateServiceImpl(
                conversationService, stateStore, writer, null, resolver, null);

        List<ReadSeqUpdate> results = service.acknowledgeBatch(List.of(
                new ReadAckCommand("u1", "s:u1:u3", 50L),
                new ReadAckCommand("u1", "s:u1:u2", 70L),
                new ReadAckCommand("u1", "g:crew", 40L),
                new ReadAckCommand("u2", "s:u1:u2", 80L)));

        assertEquals(4, results.size());
        assertEquals(50L, results.get(0).getReadSeq());
        assertTrue(results.get(0).isChanged());
        assertEquals(70L, results.get(1).getReadSeq());
        assertTrue(results.get(1).isChanged());
        assertEquals(90L, results.get(2).getReadSeq());
        assertFalse(results.get(2).isChanged());
        assertTrue(results.get(2).getNotifyUserIds().isEmpty());
        assertEquals(80L, results.get(3).getReadSeq());
        assertTrue(results.get(3).isChanged());

        verify(syncPoints).findByIds("u1", List.of("s:u1:u2", "g:crew"));
        verify(syncPoints).findByIds("u2", List.of("s:u1:u2"));
        verify(writer).enqueue("u1", "s:u1:u3", 50L);
        verify(writer).enqueue("u1", "s:u1:u2", 70L, false);
        verify(writer, never()).enqueue("u1", "g:crew", 90L);
        verify(writer, never()).enqueue("u1", "g:crew", 90L, false);
        verify(writer).enqueue("u2", "s:u1:u2", 80L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void acknowledgeBatchSameUserConversationShouldPreserveSameSeqRetryCompensationAndUnreadReset() {
        ConversationService conversationService = mock(ConversationService.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ReadSeqPersistenceWriter writer = mock(ReadSeqPersistenceWriter.class);
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        when(dispatcher.dispatchBatch(anyList())).thenReturn(List.of(true, true));

        when(stateStore.getConversationMaxSeqBatch(List.of("s:u1:u2")))
                .thenReturn(Map.of("s:u1:u2", 100L));
        when(stateStore.advanceReadSeqIfPresentBatch(List.of(
                new ConversationStateStore.ReadAdvanceIfPresentInput("u1", "s:u1:u2", 60L, 100L),
                new ConversationStateStore.ReadAdvanceIfPresentInput("u1", "s:u1:u2", 100L, 100L),
                new ConversationStateStore.ReadAdvanceIfPresentInput("u1", "s:u1:u2", 100L, 100L),
                new ConversationStateStore.ReadAdvanceIfPresentInput("u1", "s:u1:u2", 80L, 100L))))
                .thenReturn(List.of(
                        new ConversationStateStore.ReadState(60L, 40, true),
                        new ConversationStateStore.ReadState(100L, 0, true),
                        new ConversationStateStore.ReadState(100L, 0, false),
                        new ConversationStateStore.ReadState(100L, 0, false)));

        ReadStateServiceImpl service = new ReadStateServiceImpl(
                conversationService, stateStore, writer,
                ReadStateAsyncEventWriter.directForTest(dispatcher),
                ConversationVisibilityResolver.basic(stateStore, syncPoints), null);

        List<ReadSeqUpdate> results = service.acknowledgeBatch(List.of(
                new ReadAckCommand("u1", "s:u1:u2", 60L),
                new ReadAckCommand("u1", "s:u1:u2", 100L),
                new ReadAckCommand("u1", "s:u1:u2", 100L),
                new ReadAckCommand("u1", "s:u1:u2", 80L)));

        assertEquals(4, results.size());
        assertEquals(60L, results.get(0).getReadSeq());
        assertTrue(results.get(0).isChanged());
        assertEquals(100L, results.get(1).getReadSeq());
        assertTrue(results.get(1).isChanged());
        assertEquals(100L, results.get(2).getReadSeq());
        assertFalse(results.get(2).isChanged());
        assertTrue(results.get(2).getNotifyUserIds().isEmpty());
        assertEquals(100L, results.get(3).getReadSeq());
        assertFalse(results.get(3).isChanged());

        // 部分已读不清零未读；追平与同水位重试均补写并清零未读；更旧乱序 ACK 短路不写不推。
        verify(writer, times(1)).enqueue("u1", "s:u1:u2", 60L, false);
        verify(writer, times(2)).enqueue("u1", "s:u1:u2", 100L);
        verify(dispatcher, times(3)).dispatchBatch(anyList());
    }

    @Test
    void acknowledgeBatchEmptyAndSizeOneFastPathShouldDelegateCleanly() {
        ConversationService conversationService = mock(ConversationService.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ReadSeqPersistenceWriter writer = mock(ReadSeqPersistenceWriter.class);

        when(stateStore.getConversationPublished("s:u1:u2"))
                .thenReturn(new ConversationStateStore.PublishedProgress(10L, 0L));
        when(stateStore.advanceReadSeqIfPresent("u1", "s:u1:u2", 10L, 10L))
                .thenReturn(new ConversationStateStore.ReadState(10L, 0, true));

        ReadStateServiceImpl service = new ReadStateServiceImpl(
                conversationService, stateStore, writer, null,
                ConversationVisibilityResolver.basic(stateStore, syncPoints), null);

        assertTrue(service.acknowledgeBatch(null).isEmpty());
        assertTrue(service.acknowledgeBatch(List.of()).isEmpty());

        List<ReadSeqUpdate> nullSingle = service.acknowledgeBatch(Arrays.asList((ReadAckCommand) null));
        assertEquals(1, nullSingle.size());
        assertNull(nullSingle.get(0));

        List<ReadSeqUpdate> single = service.acknowledgeBatch(List.of(new ReadAckCommand("u1", "s:u1:u2", 10L)));
        assertEquals(1, single.size());
        assertEquals(10L, single.get(0).getReadSeq());
        assertTrue(single.get(0).isChanged());
        verify(stateStore, never()).advanceReadSeqIfPresentBatch(anyList());
        verify(stateStore, never()).getConversationMaxSeqBatch(anyList());
        verify(writer).enqueue("u1", "s:u1:u2", 10L);
    }

    private static Group group(String id, GroupTypeEnum type, long membershipVersion) {
        Group group = new Group();
        group.setGroupId(id);
        group.setStatus(GroupStatusEnum.NORMAL);
        group.setGroupType(type);
        group.setMembershipVersion(membershipVersion);
        return group;
    }

    private static GroupMemberEpoch epoch(String groupId, String userId, long joined, long left) {
        GroupMemberEpoch epoch = new GroupMemberEpoch();
        epoch.setGroupId(groupId);
        epoch.setUserId(userId);
        epoch.setJoinedVersion(joined);
        epoch.setLeftVersionExclusive(left);
        return epoch;
    }

    private static UserConversationSyncPoint syncPoint(String userId, String conversationId, long readSeq) {
        UserConversationSyncPoint sp = new UserConversationSyncPoint();
        sp.setUserId(userId);
        sp.setConversationId(conversationId);
        sp.setReadSeq(readSeq);
        return sp;
    }
}
