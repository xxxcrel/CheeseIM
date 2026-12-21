package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.dto.conversation.ConversationMaxSeqPage;
import com.cheeseocean.im.common.api.dto.conversation.ConversationReadSnapshot;
import com.cheeseocean.im.common.api.dto.conversation.ConversationReadSnapshotPage;
import com.cheeseocean.im.common.api.dto.conversation.PullMessages;
import com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SeqRangePage;
import com.cheeseocean.im.common.api.enums.GroupStatusEnum;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P1-03 同步补拉与冷缓存未读校准治理测试：
 * 1. 超 20 个冷会话时前 20 个经单次批量回源精确重算并预热，第 21..25 个标记 unreadPendingCalibration=true 且不污染热缓存；
 * 2. 冷扫描期间若会话发生清空（deletedSeq 推进）或群版本变更，拒绝回填过期未读并标记待校准；
 * 3. 全会话（按近期活跃优先）与显式 ID 列表均支持可续拉游标分页，无静默截断；
 * 4. 拉取响应超出字节预算时截断并保留可续拉位点与 completed=false。
 */
class P103ColdUnreadAndPaginationTest {

    private SimpleMeterRegistry registry;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        Metrics.addRegistry(registry);
    }

    @AfterEach
    void tearDown() {
        Metrics.removeRegistry(registry);
        registry.close();
    }

    @Test
    void over20ColdConversationsShouldMarkOverflowPendingCalibrationWithoutPollutingCache() {
        ConversationService conversationService = mock(ConversationService.class);
        UserConversationSyncPointRepository syncPointRepo = mock(UserConversationSyncPointRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQuery = mock(MessageHistoryQueryService.class);

        List<UserConversation> convs = new ArrayList<>(25);
        List<String> convIds = new ArrayList<>(25);
        Map<String, Long> readSeqs = new LinkedHashMap<>();
        Map<String, Long> maxSeqs = new LinkedHashMap<>();
        for (int i = 1; i <= 25; i++) {
            String cid = String.format("s:u1:peer-%02d", i);
            UserConversation uc = new UserConversation();
            uc.setOwnerUserId("u1");
            uc.setConversationId(cid);
            uc.setUpdatedAt(1000L - i);
            convs.add(uc);
            convIds.add(cid);
            readSeqs.put(cid, 2L);
            maxSeqs.put(cid, 10L);
        }
        when(conversationService.getConversations("u1", convIds)).thenReturn(convs);
        when(stateStore.getUserReadSeqBatch("u1", convIds)).thenReturn(readSeqs);
        when(stateStore.getUserMaxSeqBatch("u1", convIds)).thenReturn(maxSeqs);
        when(stateStore.getUnreadOrNullBatch(eq("u1"), anyList())).thenReturn(Map.of());
        when(syncPointRepo.findByIds(eq("u1"), anyList())).thenReturn(List.of());
        when(historyQuery.countUnreadMessagesBatch(eq("u1"), anyList())).thenAnswer(inv -> {
            List<SeqRangeRequest> ranges = inv.getArgument(1);
            assertEquals(20, ranges.size(), "单次冷回源上限必须严格限制在 20 个会话");
            Map<String, Long> exact = new LinkedHashMap<>();
            // 模拟空洞、自发与撤回后的真实未读（3 < 10 - 2 = 8）。
            for (SeqRangeRequest r : ranges) {
                exact.put(r.getConversationId(), 3L);
            }
            return exact;
        });

        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(
                conversationService,
                syncPointRepo,
                null,
                null,
                null,
                stateStore,
                historyQuery,
                mock(ReadStateService.class));

        Map<String, ConversationReadSnapshot> snapshots = service.getConversationReadSnapshots("u1", convIds);

        assertEquals(25, snapshots.size());
        verify(historyQuery, times(1)).countUnreadMessagesBatch(eq("u1"), anyList());
        for (int i = 1; i <= 20; i++) {
            String cid = String.format("s:u1:peer-%02d", i);
            ConversationReadSnapshot snap = snapshots.get(cid);
            assertEquals(3L, snap.getUnreadCount());
            assertFalse(snap.isUnreadPendingCalibration(), "前 20 个精确重算会话不得标记待校准");
            verify(stateStore).warmUnreadState("u1", cid, 10L, 2L, 3);
        }
        for (int i = 21; i <= 25; i++) {
            String cid = String.format("s:u1:peer-%02d", i);
            ConversationReadSnapshot snap = snapshots.get(cid);
            assertEquals(8L, snap.getUnreadCount(), "超预算会话返回差值上界");
            assertTrue(snap.isUnreadPendingCalibration(), "超预算会话必须显式标记待校准");
            verify(stateStore, never()).warmUnreadState(eq("u1"), eq(cid), anyLong(), anyLong(), anyInt());
        }
        assertEquals(20.0, registry.get("cheeseim.sync.cold_unread").tags("outcome", "exact").counter().count());
        assertEquals(5.0, registry.get("cheeseim.sync.cold_unread").tags("outcome", "budget_deferred").counter().count());
    }

    @Test
    void concurrentClearHistoryDuringColdUnreadScanMustSkipWarmAndMarkPendingCalibration() {
        ConversationService conversationService = mock(ConversationService.class);
        UserConversationSyncPointRepository syncPointRepo = mock(UserConversationSyncPointRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQuery = mock(MessageHistoryQueryService.class);

        String cid = "s:u1:u2";
        UserConversation uc = new UserConversation();
        uc.setOwnerUserId("u1");
        uc.setConversationId(cid);
        when(conversationService.getConversations("u1", List.of(cid))).thenReturn(List.of(uc));
        when(stateStore.getUserReadSeq("u1", cid)).thenReturn(2L);
        when(stateStore.getUserMaxSeq("u1", cid)).thenReturn(10L);
        when(stateStore.getUnreadOrNull("u1", cid)).thenReturn(null);

        AtomicBoolean clearedMidScan = new AtomicBoolean(false);
        when(syncPointRepo.findByIds("u1", List.of(cid))).thenAnswer(inv -> {
            UserConversationSyncPoint sp = new UserConversationSyncPoint();
            sp.setUserId("u1");
            sp.setConversationId(cid);
            sp.setMinSeq(0L);
            sp.setDeletedSeq(clearedMidScan.get() ? 10L : 0L);
            return List.of(sp);
        });
        when(historyQuery.countUnreadMessages(cid, "u1", 2L, 10L)).thenAnswer(inv -> {
            // 模拟冷扫描期间用户清空会话（deletedSeq 推进至 10）。
            clearedMidScan.set(true);
            return 5L;
        });

        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(
                conversationService,
                syncPointRepo,
                null,
                null,
                null,
                stateStore,
                historyQuery,
                mock(ReadStateService.class));

        Map<String, ConversationReadSnapshot> snapshots = service.getConversationReadSnapshots("u1", List.of(cid));

        assertTrue(snapshots.get(cid).isUnreadPendingCalibration(), "扫描期间清空后应保持待校准标记");
        verify(stateStore, never()).warmUnreadState(eq("u1"), eq(cid), anyLong(), anyLong(), anyInt());
        assertEquals(1.0, registry.get("cheeseim.sync.cold_unread").tags("outcome", "stale_skipped").counter().count());
    }

    @Test
    void fullAndExplicitCursorPaginationShouldCoverAllConversationsWithoutSilentTruncation() {
        ConversationService conversationService = mock(ConversationService.class);
        UserConversationSyncPointRepository syncPointRepo = mock(UserConversationSyncPointRepository.class);
        GroupRepository groupRepo = mock(GroupRepository.class);
        GroupMemberRepository memberRepo = mock(GroupMemberRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQuery = mock(MessageHistoryQueryService.class);

        UserConversation active = conv("s:u1:hot", 3000L);
        UserConversation mid = conv("s:u1:mid", 2000L);
        UserConversation oldA = conv("s:u1:old-a", 1000L);
        UserConversation oldB = conv("s:u1:old-b", 1000L);
        when(conversationService.getAllConversations("u1")).thenReturn(List.of(oldB, active, oldA, mid));
        when(conversationService.getConversations(eq("u1"), anyList())).thenAnswer(inv -> {
            List<String> reqIds = inv.getArgument(1);
            List<UserConversation> all = List.of(active, mid, oldA, oldB);
            return all.stream().filter(c -> reqIds.contains(c.getConversationId())).toList();
        });

        Group superGroup = new Group();
        superGroup.setGroupId("mega");
        superGroup.setGroupType(GroupTypeEnum.SUPER_GROUP);
        superGroup.setStatus(GroupStatusEnum.NORMAL);
        when(memberRepo.findGroupIdsByUserId("u1")).thenReturn(List.of("mega"));
        when(memberRepo.existsByGroupAndUser("mega", "u1")).thenReturn(true);
        when(groupRepo.findByIds(anyList())).thenReturn(List.of(superGroup));

        when(stateStore.getUserMaxSeqBatch(eq("u1"), anyList())).thenReturn(Map.of(
                "s:u1:hot", 30L,
                "s:u1:mid", 20L,
                "s:u1:old-a", 10L,
                "s:u1:old-b", 11L));
        when(stateStore.getUserMaxSeq("u1", "s:u1:hot")).thenReturn(30L);
        when(stateStore.getConversationPublished("g:mega"))
                .thenReturn(new ConversationStateStore.PublishedProgress(99L, 1L));
        when(stateStore.getConversationPublishedBatch(anyList()))
                .thenReturn(Map.of("g:mega", new ConversationStateStore.PublishedProgress(99L, 1L)));

        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(
                conversationService,
                syncPointRepo,
                groupRepo,
                memberRepo,
                null,
                stateStore,
                historyQuery,
                mock(ReadStateService.class));

        // 1. 全会话分页：按近期活跃优先（hot -> mid -> old-a -> old-b -> synthetic g:mega），每页 2 条。
        List<String> fullCollected = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            ConversationMaxSeqPage page = service.getConversationMaxSeqsPage("u1", null, cursor, 2);
            fullCollected.addAll(page.getMaxSeqs().keySet());
            cursor = page.getNextCursor();
            pages++;
            if (pages < 3) {
                assertTrue(page.isHasMore());
                assertNotNull(cursor);
            } else {
                assertFalse(page.isHasMore());
                assertNull(cursor);
            }
        } while (cursor != null);

        assertEquals(List.of("s:u1:hot", "s:u1:mid", "s:u1:old-a", "s:u1:old-b", "g:mega"), fullCollected);

        // 2. 显式 ID 分页：严格保留调用方顺序并按游标推进，末页 hasMore=false。
        List<String> explicitOrder = List.of("s:u1:old-b", "s:u1:hot", "s:u1:mid");
        ConversationReadSnapshotPage p1 = service.getConversationReadSnapshotsPage("u1", explicitOrder, null, 2);
        assertEquals(List.of("s:u1:old-b", "s:u1:hot"), new ArrayList<>(p1.getSnapshots().keySet()));
        assertTrue(p1.isHasMore());
        assertEquals("s:u1:hot", p1.getNextCursor());

        ConversationReadSnapshotPage p2 = service.getConversationReadSnapshotsPage("u1", explicitOrder, p1.getNextCursor(), 2);
        assertEquals(List.of("s:u1:mid"), new ArrayList<>(p2.getSnapshots().keySet()));
        assertFalse(p2.isHasMore());
        assertNull(p2.getNextCursor());
    }

    @Test
    void pullMessagesShouldEnforceTotalByteBudgetAndReturnResumableCursor() {
        ConversationService conversationService = mock(ConversationService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageHistoryQueryService historyQuery = mock(MessageHistoryQueryService.class);

        String c1 = "s:u1:c1";
        String c2 = "s:u1:c2";
        when(conversationService.getConversations("u1", List.of(c1, c2)))
                .thenReturn(List.of(conv(c1, 200L), conv(c2, 100L)));
        when(stateStore.getUserMaxSeqBatch("u1", List.of(c1, c2))).thenReturn(Map.of(c1, 10L, c2, 10L));

        SeqRangePage page1 = new SeqRangePage();
        page1.setMessages(List.of(largeMessage(1L, 1200), largeMessage(2L, 1200)));
        page1.setCoveredEndSeq(2L);
        page1.setCompleted(true);
        SeqRangePage page2 = new SeqRangePage();
        page2.setMessages(List.of(largeMessage(1L, 1200)));
        page2.setCoveredEndSeq(1L);
        page2.setCompleted(true);

        when(historyQuery.pullMessagesPagesBatch(anyList(), eq(20), eq(500), eq(2000)))
                .thenReturn(Map.of(c1, page1, c2, page2));

        ConversationVisibilityResolver resolver = ConversationVisibilityResolver.basic(
                stateStore, mock(UserConversationSyncPointRepository.class));
        ConversationSyncServiceImpl service = new ConversationSyncServiceImpl(
                conversationService, stateStore, mock(ReadStateService.class), resolver, 2000);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "messageHistoryQueryService", historyQuery);

        SeqRangeRequest r1 = range(c1, 1L, 10L);
        SeqRangeRequest r2 = range(c2, 1L, 10L);
        PullMessages pulled = service.pullMessagesBySeqRanges("u1", List.of(r1, r2), 20);

        assertEquals(1, pulled.getMessagesByConversation().get(c1).size());
        assertEquals(1L, pulled.getEndSeqByConversation().get(c1));
        assertFalse(pulled.getCompletedByConversation().get(c1), "触达字节预算的会话必须标记 completed=false");
        assertTrue(pulled.getMessagesByConversation().get(c2).isEmpty());
        assertEquals(0L, pulled.getEndSeqByConversation().get(c2));
        assertFalse(pulled.getCompletedByConversation().get(c2), "被字节预算延后的会话必须保留可续拉位置");
        assertEquals(1.0, registry.get("cheeseim.sync.pull").tags("outcome", "truncated_bytes").counter().count());
    }

    private static UserConversation conv(String id, long updatedAt) {
        UserConversation c = new UserConversation();
        c.setOwnerUserId("u1");
        c.setConversationId(id);
        c.setUpdatedAt(updatedAt);
        return c;
    }

    private static SeqRangeRequest range(String cid, long begin, long end) {
        SeqRangeRequest r = new SeqRangeRequest();
        r.setConversationId(cid);
        r.setBeginSeq(begin);
        r.setEndSeq(end);
        return r;
    }

    private static Message largeMessage(long seq, int payloadBytes) {
        Message m = new Message();
        m.setSeq(seq);
        m.setServerMsgId("srv-" + seq);
        m.setContent(new byte[payloadBytes]);
        return m;
    }
}
