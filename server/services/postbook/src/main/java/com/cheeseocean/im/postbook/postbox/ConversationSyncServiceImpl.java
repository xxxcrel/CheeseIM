package com.cheeseocean.im.postbook.postbox;

import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.ConversationSyncService;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.dto.conversation.ConversationMaxSeqPage;
import com.cheeseocean.im.common.api.dto.conversation.ConversationReadSnapshot;
import com.cheeseocean.im.common.api.dto.conversation.ConversationReadSnapshotPage;
import com.cheeseocean.im.common.api.dto.conversation.MemberVersionRange;
import com.cheeseocean.im.common.api.dto.conversation.PullMessages;
import com.cheeseocean.im.common.api.dto.conversation.ReadSeqUpdate;
import com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SeqRangePage;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.history.MessagePullBudget;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.util.ConversationIdUtil;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 会话消息同步服务实现。
 *
 * <p>负责组织 Redis 热状态、持久同步位点和历史块查询，
 * 为客户端提供基于 seq 的增量同步与精确未读快照能力。</p>
 *
 * @author xxxcrel
 */
@Service
@DubboService
public class ConversationSyncServiceImpl implements ConversationSyncService {

    private static final int DEFAULT_PULL_LIMIT = 100;
    private static final int MAX_PULL_LIMIT = 200;
    private static final int DEFAULT_SYNC_PAGE_LIMIT = 50;
    private static final int MAX_SYNC_PAGE_LIMIT = 200;
    /** 单次多会话同步拉取允许的最大会话数，避免单请求触发过量串行 RPC 与超过 Dubbo 帧上限。 */
    private static final int MAX_PULL_CONVERSATIONS_PER_CALL = 50;
    /** 单次多会话同步拉取总消息条数硬上限，防止单次 Dubbo 响应突破 8MB 帧上限，超限时剩余会话标记 completed=false 交由客户端续拉。 */
    private static final int MAX_TOTAL_PULLED_MESSAGES = 500;
    /** 单次多会话同步拉取响应总字节预算（2 MiB），与条数上限共同保护 Dubbo/HTTP 载荷。 */
    static final int DEFAULT_MAX_TOTAL_PULLED_BYTES = MessagePullBudget.DEFAULT_MAX_TOTAL_BYTES;

    private final ConversationService conversationService;
    private final ConversationStateStore conversationStateStore;
    private final ReadStateService readStateService;
    private final ConversationVisibilityResolver visibilityResolver;
    private final UserConversationSyncPointRepository syncPointRepository;
    private final int maxTotalPulledBytes;

    @DubboReference(check = false, retries = 0)
    private MessageHistoryQueryService messageHistoryQueryService;

    @Autowired
    public ConversationSyncServiceImpl(
            ConversationService conversationService,
            ConversationStateStore conversationStateStore,
            ReadStateService readStateService,
            ConversationVisibilityResolver visibilityResolver,
            ObjectProvider<UserConversationSyncPointRepository> syncPointRepositoryProvider) {
        this(
                conversationService,
                conversationStateStore,
                readStateService,
                visibilityResolver,
                syncPointRepositoryProvider == null ? null : syncPointRepositoryProvider.getIfAvailable(),
                DEFAULT_MAX_TOTAL_PULLED_BYTES);
    }

    ConversationSyncServiceImpl(
            ConversationService conversationService,
            ConversationStateStore conversationStateStore,
            ReadStateService readStateService,
            ConversationVisibilityResolver visibilityResolver) {
        this(
                conversationService,
                conversationStateStore,
                readStateService,
                visibilityResolver,
                null,
                DEFAULT_MAX_TOTAL_PULLED_BYTES);
    }

    ConversationSyncServiceImpl(
            ConversationService conversationService,
            ConversationStateStore conversationStateStore,
            ReadStateService readStateService,
            ConversationVisibilityResolver visibilityResolver,
            int maxTotalPulledBytes) {
        this(
                conversationService,
                conversationStateStore,
                readStateService,
                visibilityResolver,
                null,
                maxTotalPulledBytes);
    }

    ConversationSyncServiceImpl(
            ConversationService conversationService,
            ConversationStateStore conversationStateStore,
            ReadStateService readStateService,
            ConversationVisibilityResolver visibilityResolver,
            UserConversationSyncPointRepository syncPointRepository,
            int maxTotalPulledBytes) {
        this.conversationService = conversationService;
        this.conversationStateStore = conversationStateStore;
        this.readStateService = readStateService;
        this.visibilityResolver = visibilityResolver;
        this.syncPointRepository = syncPointRepository;
        this.maxTotalPulledBytes = Math.max(1024, maxTotalPulledBytes);
    }

    ConversationSyncServiceImpl(
            ConversationService conversationService,
            UserConversationSyncPointRepository syncPointRepository,
            ConversationStateStore conversationStateStore,
            MessageHistoryQueryService messageHistoryQueryService,
            ReadStateService readStateService) {
        this(
                conversationService,
                conversationStateStore,
                readStateService,
                ConversationVisibilityResolver.basic(conversationStateStore, syncPointRepository),
                syncPointRepository,
                DEFAULT_MAX_TOTAL_PULLED_BYTES);
        this.messageHistoryQueryService = messageHistoryQueryService;
    }

    ConversationSyncServiceImpl(
            ConversationService conversationService,
            UserConversationSyncPointRepository syncPointRepository,
            GroupRepository groupRepository,
            GroupMemberRepository groupMemberRepository,
            GroupMemberEpochRepository groupMemberEpochRepository,
            ConversationStateStore conversationStateStore,
            MessageHistoryQueryService messageHistoryQueryService,
            ReadStateService readStateService) {
        this(
                conversationService,
                conversationStateStore,
                readStateService,
                new ConversationVisibilityResolver(
                        conversationStateStore,
                        syncPointRepository,
                        groupRepository,
                        groupMemberRepository,
                        groupMemberEpochRepository),
                syncPointRepository,
                DEFAULT_MAX_TOTAL_PULLED_BYTES);
        this.messageHistoryQueryService = messageHistoryQueryService;
    }

    @Override
    public Map<String, Long> getConversationMaxSeqs(String userId, List<String> conversationIds) {
        List<String> visibleConversationIds = visibilityResolver.resolveVisibleConversationIds(
                conversationService, userId, conversationIds, messageHistoryQueryService);
        if (visibleConversationIds.isEmpty()) {
            return new LinkedHashMap<>();
        }
        Map<String, ConversationVisibilityResolver.VisibleConversationRange> resolved =
                visibilityResolver.resolveBatch(userId, visibleConversationIds, messageHistoryQueryService);
        Map<String, Long> maxSeqs = new LinkedHashMap<>(resolved.size());
        // 权限 fail-closed：仅输出经可见性与归属校验通过的会话 publishedMaxSeq。
        for (String convId : visibleConversationIds) {
            ConversationVisibilityResolver.VisibleConversationRange range = resolved.get(convId);
            if (range != null && range.authorized()) {
                maxSeqs.put(convId, range.publishedMaxSeq());
            }
        }
        return maxSeqs;
    }

    @Override
    public ConversationMaxSeqPage getConversationMaxSeqsPage(
            String userId,
            List<String> conversationIds,
            String cursor,
            int limit) {
        ConversationMaxSeqPage page = new ConversationMaxSeqPage();
        if (isBlank(userId)) {
            return page;
        }
        ConversationPageSlice slice = sliceConversationsForPage(userId, conversationIds, cursor, limit);
        if (!slice.conversationIds().isEmpty()) {
            page.setMaxSeqs(new LinkedHashMap<>(getConversationMaxSeqs(userId, slice.conversationIds())));
        }
        page.setNextCursor(slice.nextCursor());
        page.setHasMore(slice.hasMore());
        return page;
    }

    @Override
    public ConversationReadSnapshotPage getConversationReadSnapshotsPage(
            String userId,
            List<String> conversationIds,
            String cursor,
            int limit) {
        ConversationReadSnapshotPage page = new ConversationReadSnapshotPage();
        if (isBlank(userId)) {
            return page;
        }
        ConversationPageSlice slice = sliceConversationsForPage(userId, conversationIds, cursor, limit);
        if (!slice.conversationIds().isEmpty()) {
            page.setSnapshots(new LinkedHashMap<>(getConversationReadSnapshots(userId, slice.conversationIds())));
        }
        page.setNextCursor(slice.nextCursor());
        page.setHasMore(slice.hasMore());
        return page;
    }

    @Override
    public PullMessages pullMessagesBySeqRanges(String userId, List<SeqRangeRequest> ranges, int limitPerConversation) {
        PullMessages response = new PullMessages();
        if (isBlank(userId) || ranges == null || ranges.isEmpty()) {
            return response;
        }
        int effectiveLimit = limitPerConversation <= 0
                ? DEFAULT_PULL_LIMIT
                : Math.min(limitPerConversation, MAX_PULL_LIMIT);
        List<String> visibleList = visibilityResolver.resolveVisibleConversationIds(
                conversationService,
                userId,
                ranges.stream()
                        .map(SeqRangeRequest::getConversationId)
                        .filter(Objects::nonNull)
                        .collect(Collectors.toCollection(ArrayList::new)),
                messageHistoryQueryService
        );
        Map<String, ConversationVisibilityResolver.VisibleConversationRange> visibleByConv = visibleList.isEmpty()
                ? Map.of()
                : visibilityResolver.resolveBatch(userId, visibleList, messageHistoryQueryService);
        List<SeqRangeRequest> effectiveRanges = new ArrayList<>();
        boolean truncatedByConversations = false;
        int plannedConversations = 0;
        for (SeqRangeRequest range : ranges) {
            if (range == null || isBlank(range.getConversationId())) {
                continue;
            }
            String conversationId = range.getConversationId();
            ConversationVisibilityResolver.VisibleConversationRange visible = visibleByConv.get(conversationId);
            // 权限 fail-closed 或无效区间直接返回空集与 completed=true，不暴露会话存在性与历史。
            if (visible == null || !visible.authorized()
                    || range.getBeginSeq() <= 0 || range.getEndSeq() < range.getBeginSeq()) {
                response.getMessagesByConversation().put(conversationId, new ArrayList<>());
                response.getEndSeqByConversation().put(conversationId, Math.max(0L, range.getBeginSeq() - 1L));
                response.getCompletedByConversation().put(conversationId, Boolean.TRUE);
                continue;
            }
            // 超出单次调用会话预算的合法会话标记 completed=false，交由客户端分批续拉。
            if (plannedConversations >= MAX_PULL_CONVERSATIONS_PER_CALL) {
                truncatedByConversations = true;
                response.getMessagesByConversation().put(conversationId, new ArrayList<>());
                response.getEndSeqByConversation().put(conversationId, Math.max(0L, range.getBeginSeq() - 1L));
                response.getCompletedByConversation().put(conversationId, Boolean.FALSE);
                continue;
            }
            plannedConversations++;
            // 对齐会话可见窗口：下界跳过已清空/不可见 minSeq，上界钳制到已提交 publishedMaxSeq（不暴露未提交号段）。
            long minVisibleSeq = visible.minSeq();
            long effectiveBeginSeq = minVisibleSeq > 0L
                    ? Math.max(range.getBeginSeq(), minVisibleSeq + 1L)
                    : range.getBeginSeq();
            long maxVisibleSeq = visible.publishedMaxSeq();
            long effectiveEndSeq = Math.min(range.getEndSeq(), maxVisibleSeq);
            if (effectiveEndSeq < effectiveBeginSeq) {
                response.getMessagesByConversation().put(conversationId, new ArrayList<>());
                response.getEndSeqByConversation().put(conversationId, Math.max(0L, effectiveBeginSeq - 1L));
                response.getCompletedByConversation().put(conversationId, Boolean.TRUE);
                continue;
            }
            SeqRangeRequest effective = new SeqRangeRequest();
            effective.setConversationId(conversationId);
            effective.setBeginSeq(effectiveBeginSeq);
            effective.setEndSeq(effectiveEndSeq);
            effective.setVisibleVersionRanges(visible.visibleVersionRanges());
            effectiveRanges.add(effective);
        }

        if (effectiveRanges.isEmpty()) {
            ImMetrics.syncPull(truncatedByConversations
                    ? MessagePullBudget.TruncationReason.CONVERSATIONS.metricOutcome()
                    : MessagePullBudget.TruncationReason.NONE.metricOutcome());
            return response;
        }

        if (messageHistoryQueryService == null) {
            throw new IllegalStateException("MessageHistoryQueryService is unavailable");
        }
        // 多会话合并为单次批量 Dubbo RPC，单会话走单次分页查询；两路共用同一预算裁剪与三 Map 填充逻辑。
        Map<String, SeqRangePage> pages = fetchPullPages(effectiveRanges, effectiveLimit);
        MessagePullBudget.Tracker tracker = new MessagePullBudget.Tracker(MAX_TOTAL_PULLED_MESSAGES, maxTotalPulledBytes);
        populatePullResponse(response, effectiveRanges, pages, tracker);
        ImMetrics.syncPull(tracker.truncationReason(truncatedByConversations).metricOutcome());
        return response;
    }

    private Map<String, SeqRangePage> fetchPullPages(List<SeqRangeRequest> effectiveRanges, int effectiveLimit) {
        if (effectiveRanges.size() > 1) {
            Map<String, SeqRangePage> batchPages = messageHistoryQueryService.pullMessagesPagesBatch(
                    effectiveRanges, effectiveLimit, MAX_TOTAL_PULLED_MESSAGES, maxTotalPulledBytes);
            if (batchPages == null) {
                throw new IllegalStateException("History query service returned null batch pages");
            }
            return batchPages;
        }
        SeqRangeRequest single = effectiveRanges.get(0);
        String conversationId = single.getConversationId();
        int perConvLimit = Math.min(effectiveLimit, MAX_TOTAL_PULLED_MESSAGES);
        List<MemberVersionRange> versionRanges = single.getVisibleVersionRanges();
        SeqRangePage page = versionRanges == null
                ? messageHistoryQueryService.pullMessagesPageBySeqRange(
                        conversationId,
                        single.getBeginSeq(),
                        single.getEndSeq(),
                        perConvLimit)
                : messageHistoryQueryService.pullMessagesPageBySeqRange(
                        conversationId,
                        single.getBeginSeq(),
                        single.getEndSeq(),
                        perConvLimit,
                        versionRanges);
        if (page == null) {
            throw new IllegalStateException(
                    "History query service returned null page: conversationId=" + conversationId);
        }
        return Map.of(conversationId, page);
    }

    private void populatePullResponse(
            PullMessages response,
            List<SeqRangeRequest> effectiveRanges,
            Map<String, SeqRangePage> pages,
            MessagePullBudget.Tracker tracker) {
        for (SeqRangeRequest effective : effectiveRanges) {
            String conversationId = effective.getConversationId();
            SeqRangePage page = pages.get(conversationId);
            MessagePullBudget.FitResult fit = (tracker.isTruncatedByBytes() || page == null)
                    ? tracker.defer(effective.getBeginSeq())
                    : tracker.fit(
                            page.getMessages(),
                            effective.getBeginSeq(),
                            page.getCoveredEndSeq(),
                            page.isCompleted());
            response.getMessagesByConversation().put(conversationId, fit.messages());
            response.getEndSeqByConversation().put(conversationId, fit.coveredEndSeq());
            response.getCompletedByConversation().put(conversationId, fit.completed());
        }
    }

    @Override
    public Map<String, ConversationReadSnapshot> getConversationReadSnapshots(String userId, List<String> conversationIds) {
        List<String> visibleConversationIds = visibilityResolver.resolveVisibleConversationIds(
                conversationService, userId, conversationIds, messageHistoryQueryService);
        Map<String, ConversationReadSnapshot> snapshots = new LinkedHashMap<>();
        if (visibleConversationIds.isEmpty()) {
            return snapshots;
        }
        // 同步位点对齐：批量读取持久/热态 readSeq 与统一会话可见上界，直接按水位差值计算未读数。
        Map<String, Long> readSeqByConv = visibilityResolver.resolveReadSeqBatch(userId, visibleConversationIds);
        Map<String, ConversationVisibilityResolver.VisibleConversationRange> visibleByConv =
                visibilityResolver.resolveBatch(userId, visibleConversationIds, messageHistoryQueryService);
        Map<String, UserConversationSyncPoint> peerSyncPointByConv =
                loadPeerSyncPointsBatch(userId, visibleConversationIds, visibleByConv);

        for (String conversationId : visibleConversationIds) {
            ConversationVisibilityResolver.VisibleConversationRange visible = visibleByConv.get(conversationId);
            if (visible == null || !visible.authorized()) {
                continue;
            }
            long readSeq = Math.max(
                    Math.max(0L, readSeqByConv.getOrDefault(conversationId, 0L)),
                    Math.max(0L, visible.persistedReadSeq()));
            long effectiveAfterSeq = Math.max(readSeq, visible.minSeq());
            long maxSeq = visible.publishedMaxSeq();
            long unread = Math.max(0L, maxSeq - effectiveAfterSeq);

            ConversationReadSnapshot snapshot = new ConversationReadSnapshot();
            snapshot.setConversationId(conversationId);
            snapshot.setReadSeq(readSeq);
            snapshot.setMaxSeq(maxSeq);
            snapshot.setUnreadCount(unread);
            snapshot.setUnreadPendingCalibration(false);
            UserConversationSyncPoint peerSp = peerSyncPointByConv.get(conversationId);
            snapshot.setPeerDeliveredSeq(peerSp == null ? 0L : Math.max(0L, peerSp.getDeliveredSeq()));
            long peerReadSeq = peerSp == null ? 0L : Math.max(0L, peerSp.getReadSeq());
            String peerUserId = ConversationIdUtil.peerUser(conversationId, userId);
            if (!isBlank(peerUserId) && conversationStateStore != null) {
                Long hotPeerRead = conversationStateStore.getUserReadSeq(peerUserId, conversationId);
                if (hotPeerRead != null && hotPeerRead > peerReadSeq) {
                    peerReadSeq = hotPeerRead;
                }
            }
            snapshot.setPeerReadSeq(peerReadSeq);
            snapshots.put(conversationId, snapshot);
        }
        return snapshots;
    }

    private Map<String, UserConversationSyncPoint> loadPeerSyncPointsBatch(
            String userId,
            List<String> visibleConversationIds,
            Map<String, ConversationVisibilityResolver.VisibleConversationRange> visibleByConv) {
        if (syncPointRepository == null || visibleConversationIds.isEmpty()) {
            return Map.of();
        }
        List<UserConversationRepository.ConversationKey> peerKeys = new ArrayList<>();
        for (String conversationId : visibleConversationIds) {
            ConversationVisibilityResolver.VisibleConversationRange visible = visibleByConv.get(conversationId);
            if (visible == null || !visible.authorized()) {
                continue;
            }
            String peerUserId = ConversationIdUtil.peerUser(conversationId, userId);
            if (!isBlank(peerUserId)) {
                peerKeys.add(new UserConversationRepository.ConversationKey(peerUserId, conversationId));
            }
        }
        if (peerKeys.isEmpty()) {
            return Map.of();
        }
        List<UserConversationSyncPoint> points = syncPointRepository.findByKeys(peerKeys);
        if (points == null || points.isEmpty()) {
            return Map.of();
        }
        Map<String, UserConversationSyncPoint> result = new LinkedHashMap<>(points.size());
        for (UserConversationSyncPoint sp : points) {
            if (sp != null && !isBlank(sp.getConversationId())) {
                result.put(sp.getConversationId(), sp);
            }
        }
        return result;
    }

    private ConversationPageSlice sliceConversationsForPage(
            String userId,
            List<String> conversationIds,
            String cursor,
            int limit) {
        int pageSize = limit <= 0 ? DEFAULT_SYNC_PAGE_LIMIT : Math.min(limit, MAX_SYNC_PAGE_LIMIT);
        if (conversationIds != null && !conversationIds.isEmpty()) {
            List<String> deduped = new ArrayList<>(new LinkedHashSet<>(
                    conversationIds.stream().filter(id -> !isBlank(id)).toList()));
            int startIndex = 0;
            if (!isBlank(cursor)) {
                int idx = deduped.indexOf(cursor);
                if (idx >= 0) {
                    startIndex = idx + 1;
                }
            }
            if (startIndex >= deduped.size()) {
                return new ConversationPageSlice(List.of(), null, false);
            }
            int endIndex = Math.min(deduped.size(), startIndex + pageSize);
            List<String> slice = deduped.subList(startIndex, endIndex);
            boolean hasMore = endIndex < deduped.size();
            String nextCursor = hasMore ? slice.get(slice.size() - 1) : null;
            return new ConversationPageSlice(slice, nextCursor, hasMore);
        }

        List<ConversationVisibilityResolver.OrderedConversationEntry> ordered =
                visibilityResolver.resolveOrderedFullVisibleConversations(
                        conversationService, userId, messageHistoryQueryService);
        if (ordered.isEmpty()) {
            return new ConversationPageSlice(List.of(), null, false);
        }
        List<ConversationVisibilityResolver.OrderedConversationEntry> filtered = filterAfterFullCursor(ordered, cursor);
        if (filtered.isEmpty()) {
            return new ConversationPageSlice(List.of(), null, false);
        }
        int endIndex = Math.min(filtered.size(), pageSize);
        List<ConversationVisibilityResolver.OrderedConversationEntry> pageEntries = filtered.subList(0, endIndex);
        boolean hasMore = endIndex < filtered.size();
        String nextCursor = hasMore ? pageEntries.get(pageEntries.size() - 1).toCursor() : null;
        List<String> pageIds = pageEntries.stream()
                .map(ConversationVisibilityResolver.OrderedConversationEntry::conversationId)
                .toList();
        return new ConversationPageSlice(pageIds, nextCursor, hasMore);
    }

    private List<ConversationVisibilityResolver.OrderedConversationEntry> filterAfterFullCursor(
            List<ConversationVisibilityResolver.OrderedConversationEntry> ordered,
            String cursor) {
        if (isBlank(cursor)) {
            return ordered;
        }
        int sep = cursor.indexOf('|');
        if (sep > 0 && sep < cursor.length() - 1) {
            try {
                long cursorSortTime = Long.parseLong(cursor.substring(0, sep));
                String cursorConvId = cursor.substring(sep + 1);
                List<ConversationVisibilityResolver.OrderedConversationEntry> after = new ArrayList<>();
                for (ConversationVisibilityResolver.OrderedConversationEntry entry : ordered) {
                    if (entry.sortTime() < cursorSortTime
                            || (entry.sortTime() == cursorSortTime && entry.conversationId().compareTo(cursorConvId) > 0)) {
                        after.add(entry);
                    }
                }
                return after;
            } catch (NumberFormatException ignored) {
                // 回退按 conversationId 精确匹配游标。
            }
        }
        for (int i = 0; i < ordered.size(); i++) {
            if (cursor.equals(ordered.get(i).conversationId())) {
                return ordered.subList(i + 1, ordered.size());
            }
        }
        return ordered;
    }

    private record ConversationPageSlice(List<String> conversationIds, String nextCursor, boolean hasMore) {
    }

    @Override
    public ReadSeqUpdate ackReadSeq(String userId, String conversationId, long readSeq) {
        return readStateService.acknowledge(userId, conversationId, readSeq);
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
