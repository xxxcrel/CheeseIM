package com.cheeseocean.im.postbook.service.conversation;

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
import com.cheeseocean.im.common.core.business.repository.ConversationSequenceRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.annotation.DubboService;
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
 * <p>负责组织 Redis 热状态、Mongo 同步位点和历史块查询，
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
    static final int DEFAULT_MAX_TOTAL_PULLED_BYTES = 2 * 1024 * 1024;
    /** 单次读快照允许冷回源扫描历史块精确重算未读的会话上限，防止重连风暴击穿 postmaster 与历史库。 */
    private static final int MAX_COLD_UNREAD_RECOUNTS_PER_CALL = 20;

    private final ConversationService conversationService;
    private final ConversationStateStore conversationStateStore;
    private final ReadStateService readStateService;
    private final ConversationVisibilityResolver visibilityResolver;
    private final int maxTotalPulledBytes;

    @DubboReference(check = false, retries = 0)
    private MessageHistoryQueryService messageHistoryQueryService;

    @Autowired
    public ConversationSyncServiceImpl(
            ConversationService conversationService,
            ConversationStateStore conversationStateStore,
            ReadStateService readStateService,
            ConversationVisibilityResolver visibilityResolver) {
        this(conversationService, conversationStateStore, readStateService,
                visibilityResolver, DEFAULT_MAX_TOTAL_PULLED_BYTES);
    }

    ConversationSyncServiceImpl(
            ConversationService conversationService,
            ConversationStateStore conversationStateStore,
            ReadStateService readStateService,
            ConversationVisibilityResolver visibilityResolver,
            int maxTotalPulledBytes) {
        this.conversationService = conversationService;
        this.conversationStateStore = conversationStateStore;
        this.readStateService = readStateService;
        this.visibilityResolver = visibilityResolver;
        this.maxTotalPulledBytes = Math.max(1024, maxTotalPulledBytes);
    }

    ConversationSyncServiceImpl(
            ConversationService conversationService,
            ConversationSequenceRepository conversationSequenceRepository,
            UserConversationSyncPointRepository syncPointRepository,
            ConversationStateStore conversationStateStore,
            MessageHistoryQueryService messageHistoryQueryService,
            ReadStateService readStateService) {
        this(
                conversationService,
                conversationStateStore,
                readStateService,
                ConversationVisibilityResolver.basic(conversationStateStore, syncPointRepository));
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
                        groupMemberEpochRepository));
        this.messageHistoryQueryService = messageHistoryQueryService;
    }

    @Override
    public Map<String, Long> getConversationMaxSeqs(String userId, List<String> conversationIds) {
        List<String> visibleConversationIds = visibilityResolver.resolveVisibleConversationIds(
                conversationService, userId, conversationIds);
        if (visibleConversationIds.isEmpty()) {
            return new LinkedHashMap<>();
        }
        Map<String, ConversationVisibilityResolver.VisibleConversationRange> resolved =
                visibilityResolver.resolveBatch(userId, visibleConversationIds, messageHistoryQueryService);
        Map<String, Long> maxSeqs = new LinkedHashMap<>(resolved.size());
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
                        .collect(Collectors.toCollection(ArrayList::new))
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
            if (visible == null || !visible.authorized()
                    || range.getBeginSeq() <= 0 || range.getEndSeq() < range.getBeginSeq()) {
                response.getMessagesByConversation().put(conversationId, new ArrayList<>());
                response.getEndSeqByConversation().put(conversationId, Math.max(0L, range.getBeginSeq() - 1L));
                response.getCompletedByConversation().put(conversationId, Boolean.TRUE);
                continue;
            }
            if (plannedConversations >= MAX_PULL_CONVERSATIONS_PER_CALL) {
                truncatedByConversations = true;
                response.getMessagesByConversation().put(conversationId, new ArrayList<>());
                response.getEndSeqByConversation().put(conversationId, Math.max(0L, range.getBeginSeq() - 1L));
                response.getCompletedByConversation().put(conversationId, Boolean.FALSE);
                continue;
            }
            plannedConversations++;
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
            ImMetrics.syncPull(truncatedByConversations ? "truncated_conversations" : "completed");
            return response;
        }

        // 多会话优先合并为单次批量 Dubbo RPC，并叠加消息条数与响应字节双预算保护。
        Map<String, SeqRangePage> batchPages = effectiveRanges.size() > 1
                ? messageHistoryQueryService.pullMessagesPagesBatch(
                        effectiveRanges, effectiveLimit, MAX_TOTAL_PULLED_MESSAGES, maxTotalPulledBytes)
                : null;
        if (batchPages != null) {
            int totalMessages = 0;
            int totalBytes = 0;
            boolean truncatedByBytes = false;
            boolean truncatedByMessages = false;
            for (SeqRangeRequest effective : effectiveRanges) {
                String conversationId = effective.getConversationId();
                SeqRangePage page = batchPages.get(conversationId);
                if (truncatedByBytes) {
                    response.getMessagesByConversation().put(conversationId, new ArrayList<>());
                    response.getEndSeqByConversation().put(conversationId, Math.max(0L, effective.getBeginSeq() - 1L));
                    response.getCompletedByConversation().put(conversationId, Boolean.FALSE);
                    continue;
                }
                if (page != null) {
                    List<Message> rawMessages = page.getMessages() == null ? new ArrayList<>() : page.getMessages();
                    List<Message> fitted = new ArrayList<>(rawMessages.size());
                    boolean convTruncatedByBytes = false;
                    for (Message msg : rawMessages) {
                        int msgBytes = estimateMessageBytes(msg);
                        if ((totalMessages + fitted.size()) > 0 && (totalBytes + msgBytes) > maxTotalPulledBytes) {
                            convTruncatedByBytes = true;
                            truncatedByBytes = true;
                            break;
                        }
                        fitted.add(msg);
                        totalBytes += msgBytes;
                    }
                    totalMessages += fitted.size();
                    long coveredEnd = convTruncatedByBytes
                            ? (fitted.isEmpty()
                                    ? Math.max(0L, effective.getBeginSeq() - 1L)
                                    : fitted.get(fitted.size() - 1).getSeq())
                            : page.getCoveredEndSeq();
                    boolean completed = !convTruncatedByBytes && page.isCompleted();
                    if (!completed && totalMessages >= MAX_TOTAL_PULLED_MESSAGES) {
                        truncatedByMessages = true;
                    }
                    response.getMessagesByConversation().put(conversationId, fitted);
                    response.getEndSeqByConversation().put(conversationId, coveredEnd);
                    response.getCompletedByConversation().put(conversationId, completed);
                } else {
                    response.getMessagesByConversation().put(conversationId, new ArrayList<>());
                    response.getEndSeqByConversation().put(conversationId, Math.max(0L, effective.getBeginSeq() - 1L));
                    response.getCompletedByConversation().put(conversationId, Boolean.FALSE);
                }
            }
            recordSyncPullMetric(truncatedByConversations, truncatedByMessages, truncatedByBytes);
            return response;
        }

        int totalPulledMessages = 0;
        int totalPulledBytes = 0;
        boolean truncatedByMessages = false;
        boolean truncatedByBytes = false;
        for (SeqRangeRequest effective : effectiveRanges) {
            String conversationId = effective.getConversationId();
            if (totalPulledMessages >= MAX_TOTAL_PULLED_MESSAGES
                    || truncatedByBytes
                    || (totalPulledMessages > 0 && totalPulledBytes >= maxTotalPulledBytes)) {
                if (totalPulledMessages >= MAX_TOTAL_PULLED_MESSAGES) {
                    truncatedByMessages = true;
                } else {
                    truncatedByBytes = true;
                }
                response.getMessagesByConversation().put(conversationId, new ArrayList<>());
                response.getEndSeqByConversation().put(conversationId, Math.max(0L, effective.getBeginSeq() - 1L));
                response.getCompletedByConversation().put(conversationId, Boolean.FALSE);
                continue;
            }
            int remainingMessageBudget = Math.max(1, MAX_TOTAL_PULLED_MESSAGES - totalPulledMessages);
            int perConvLimit = Math.min(effectiveLimit, remainingMessageBudget);
            List<MemberVersionRange> versionRanges = effective.getVisibleVersionRanges();
            SeqRangePage page = versionRanges == null
                    ? messageHistoryQueryService.pullMessagesPageBySeqRange(
                            conversationId,
                            effective.getBeginSeq(),
                            effective.getEndSeq(),
                            perConvLimit)
                    : messageHistoryQueryService.pullMessagesPageBySeqRange(
                            conversationId,
                            effective.getBeginSeq(),
                            effective.getEndSeq(),
                            perConvLimit,
                            versionRanges);
            List<Message> rawMessages;
            long returnedEndSeq;
            boolean completed;
            if (page != null) {
                rawMessages = page.getMessages() == null ? new ArrayList<>() : page.getMessages();
                returnedEndSeq = page.getCoveredEndSeq();
                completed = page.isCompleted();
            } else {
                rawMessages = messageHistoryQueryService.pullMessagesBySeqRange(
                        conversationId,
                        effective.getBeginSeq(),
                        effective.getEndSeq(),
                        perConvLimit
                );
                if (rawMessages == null) {
                    rawMessages = new ArrayList<>();
                }
                returnedEndSeq = rawMessages.isEmpty()
                        ? Math.max(0L, effective.getBeginSeq() - 1L)
                        : rawMessages.get(rawMessages.size() - 1).getSeq();
                completed = returnedEndSeq >= effective.getEndSeq() || rawMessages.size() < perConvLimit;
            }

            List<Message> messages = new ArrayList<>(rawMessages.size());
            boolean convTruncatedByBytes = false;
            for (Message msg : rawMessages) {
                int msgBytes = estimateMessageBytes(msg);
                if ((totalPulledMessages + messages.size()) > 0 && (totalPulledBytes + msgBytes) > maxTotalPulledBytes) {
                    convTruncatedByBytes = true;
                    truncatedByBytes = true;
                    break;
                }
                messages.add(msg);
                totalPulledBytes += msgBytes;
            }
            if (convTruncatedByBytes) {
                returnedEndSeq = messages.isEmpty()
                        ? Math.max(0L, effective.getBeginSeq() - 1L)
                        : messages.get(messages.size() - 1).getSeq();
                completed = false;
            }
            totalPulledMessages += messages.size();
            response.getMessagesByConversation().put(conversationId, messages);
            response.getEndSeqByConversation().put(conversationId, returnedEndSeq);
            response.getCompletedByConversation().put(conversationId, completed);
        }
        recordSyncPullMetric(truncatedByConversations, truncatedByMessages, truncatedByBytes);
        return response;
    }

    @Override
    public Map<String, ConversationReadSnapshot> getConversationReadSnapshots(String userId, List<String> conversationIds) {
        List<String> visibleConversationIds = visibilityResolver.resolveVisibleConversationIds(
                conversationService, userId, conversationIds);
        Map<String, ConversationReadSnapshot> snapshots = new LinkedHashMap<>();
        if (visibleConversationIds.isEmpty()) {
            return snapshots;
        }
        Map<String, Long> readSeqByConv = visibilityResolver.resolveReadSeqBatch(userId, visibleConversationIds);
        Map<String, ConversationVisibilityResolver.VisibleConversationRange> visibleByConv =
                visibilityResolver.resolveBatch(userId, visibleConversationIds, messageHistoryQueryService);
        List<String> nonSuperGroupIds = new ArrayList<>(visibleConversationIds.size());
        for (String convId : visibleConversationIds) {
            ConversationVisibilityResolver.VisibleConversationRange visible = visibleByConv.get(convId);
            if (visible != null && visible.authorized() && !visible.superGroup()) {
                nonSuperGroupIds.add(convId);
            }
        }
        Map<String, Integer> hotUnreadByConv;
        if (nonSuperGroupIds.isEmpty()) {
            hotUnreadByConv = Map.of();
        } else if (nonSuperGroupIds.size() == 1) {
            String singleId = nonSuperGroupIds.get(0);
            Integer singleUnread = conversationStateStore.getUnreadOrNull(userId, singleId);
            hotUnreadByConv = singleUnread == null ? Map.of() : Map.of(singleId, singleUnread);
        } else {
            hotUnreadByConv = conversationStateStore.getUnreadOrNullBatch(userId, nonSuperGroupIds);
        }
        // 先收集需要冷回源精确统计的会话（最多 MAX_COLD_UNREAD_RECOUNTS_PER_CALL 条），多会话合并为单次批量 Dubbo RPC。
        List<SeqRangeRequest> coldRanges = new ArrayList<>();
        List<ConversationVisibilityResolver.VisibleConversationRange> coldWarmCandidates = new ArrayList<>();
        for (String conversationId : visibleConversationIds) {
            if (coldRanges.size() >= MAX_COLD_UNREAD_RECOUNTS_PER_CALL) {
                break;
            }
            ConversationVisibilityResolver.VisibleConversationRange visible = visibleByConv.get(conversationId);
            if (visible == null || !visible.authorized()) {
                continue;
            }
            if (!visible.superGroup() && hotUnreadByConv.get(conversationId) != null) {
                continue;
            }
            long readSeq = readSeqByConv.getOrDefault(conversationId, 0L);
            long effectiveAfterSeq = Math.max(readSeq, visible.minSeq());
            long maxSeq = visible.publishedMaxSeq();
            if (maxSeq > effectiveAfterSeq) {
                SeqRangeRequest range = new SeqRangeRequest();
                range.setConversationId(conversationId);
                range.setBeginSeq(effectiveAfterSeq);
                range.setEndSeq(maxSeq);
                range.setVisibleVersionRanges(visible.visibleVersionRanges());
                coldRanges.add(range);
                if (!visible.superGroup()) {
                    coldWarmCandidates.add(visible);
                }
            }
        }
        Map<String, Long> batchColdUnread = resolveColdUnreadBatch(userId, coldRanges);
        Map<String, Long> resolvedColdExact = new LinkedHashMap<>(coldRanges.size());
        if (coldRanges.size() == 1 && messageHistoryQueryService != null) {
            SeqRangeRequest single = coldRanges.get(0);
            long exact = single.getVisibleVersionRanges() == null
                    ? messageHistoryQueryService.countUnreadMessages(
                            single.getConversationId(), userId, single.getBeginSeq(), single.getEndSeq())
                    : messageHistoryQueryService.countUnreadMessages(
                            single.getConversationId(), userId, single.getBeginSeq(), single.getEndSeq(),
                            single.getVisibleVersionRanges());
            resolvedColdExact.put(single.getConversationId(), exact);
        } else if (!batchColdUnread.isEmpty()) {
            resolvedColdExact.putAll(batchColdUnread);
        }
        // 回填前批量校验扫描期间 minSeq/deletedSeq 与群成员版本未发生漂移，防止陈旧冷扫污染热缓存。
        Set<String> validWarmIds = coldWarmCandidates.isEmpty()
                ? Set.of()
                : visibilityResolver.validateWarmSnapshotsBatch(userId, coldWarmCandidates);

        int coldRecounts = 0;
        for (String conversationId : visibleConversationIds) {
            ConversationVisibilityResolver.VisibleConversationRange visible = visibleByConv.get(conversationId);
            if (visible == null || !visible.authorized()) {
                continue;
            }
            boolean isSuperGroup = visible.superGroup();
            long readSeq = readSeqByConv.getOrDefault(conversationId, 0L);
            long effectiveAfterSeq = Math.max(readSeq, visible.minSeq());
            long maxSeq = visible.publishedMaxSeq();
            Integer hotUnread = isSuperGroup ? null : hotUnreadByConv.get(conversationId);
            long unread;
            boolean pendingCalibration = false;
            if (hotUnread != null) {
                unread = Math.max(0L, hotUnread);
            } else if (maxSeq <= effectiveAfterSeq) {
                if (!isSuperGroup) {
                    conversationStateStore.warmUnreadState(userId, conversationId, maxSeq, readSeq, 0);
                }
                unread = 0L;
            } else if (coldRecounts < MAX_COLD_UNREAD_RECOUNTS_PER_CALL) {
                coldRecounts++;
                Long exact = resolvedColdExact.get(conversationId);
                if (exact == null && messageHistoryQueryService != null) {
                    exact = visible.visibleVersionRanges() == null
                            ? messageHistoryQueryService.countUnreadMessages(
                                    conversationId, userId, effectiveAfterSeq, maxSeq)
                            : messageHistoryQueryService.countUnreadMessages(
                                    conversationId, userId, effectiveAfterSeq, maxSeq, visible.visibleVersionRanges());
                }
                if (exact != null && exact >= 0L) {
                    unread = exact;
                    if (!isSuperGroup) {
                        if (validWarmIds.contains(conversationId)) {
                            int clamped = (int) Math.min(Integer.MAX_VALUE, exact);
                            conversationStateStore.warmUnreadState(userId, conversationId, maxSeq, readSeq, clamped);
                            ImMetrics.coldUnreadCalibration("exact");
                        } else {
                            // 扫描期间已清空或群成员版本变更，拒绝写入过期热缓存并保留待校准标记。
                            pendingCalibration = true;
                            ImMetrics.coldUnreadCalibration("stale_skipped");
                        }
                    } else {
                        ImMetrics.coldUnreadCalibration("exact");
                    }
                } else {
                    unread = isSuperGroup
                            ? Math.max(0L, maxSeq - effectiveAfterSeq)
                            : Math.max(0L, conversationStateStore.getUnread(userId, conversationId));
                    pendingCalibration = true;
                    ImMetrics.coldUnreadCalibration("budget_deferred");
                }
            } else {
                // 超出单次冷回源预算时返回差值上界并显式标记待校准，严禁污染热缓存。
                unread = Math.max(0L, maxSeq - effectiveAfterSeq);
                pendingCalibration = true;
                ImMetrics.coldUnreadCalibration("budget_deferred");
            }

            ConversationReadSnapshot snapshot = new ConversationReadSnapshot();
            snapshot.setConversationId(conversationId);
            snapshot.setReadSeq(readSeq);
            snapshot.setMaxSeq(maxSeq);
            snapshot.setUnreadCount(unread);
            snapshot.setUnreadPendingCalibration(pendingCalibration);
            snapshots.put(conversationId, snapshot);
        }
        return snapshots;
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
                visibilityResolver.resolveOrderedFullVisibleConversations(conversationService, userId);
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

    private static int estimateMessageBytes(Message msg) {
        if (msg == null) {
            return 0;
        }
        int bytes = 256;
        if (msg.getContent() != null) {
            bytes += msg.getContent().length;
        }
        if (msg.getAttributes() != null) {
            for (Map.Entry<String, String> entry : msg.getAttributes().entrySet()) {
                if (entry.getKey() != null) {
                    bytes += entry.getKey().length();
                }
                if (entry.getValue() != null) {
                    bytes += entry.getValue().length();
                }
            }
        }
        return bytes;
    }

    private static void recordSyncPullMetric(
            boolean truncatedByConversations,
            boolean truncatedByMessages,
            boolean truncatedByBytes) {
        if (truncatedByBytes) {
            ImMetrics.syncPull("truncated_bytes");
        } else if (truncatedByMessages) {
            ImMetrics.syncPull("truncated_messages");
        } else if (truncatedByConversations) {
            ImMetrics.syncPull("truncated_conversations");
        } else {
            ImMetrics.syncPull("completed");
        }
    }

    private Map<String, Long> resolveColdUnreadBatch(String userId, List<SeqRangeRequest> coldRanges) {
        if (messageHistoryQueryService == null || coldRanges.size() <= 1) {
            return Map.of();
        }
        Map<String, Long> result = messageHistoryQueryService.countUnreadMessagesBatch(userId, coldRanges);
        return result == null ? Map.of() : result;
    }

    @Override
    public ReadSeqUpdate ackReadSeq(String userId, String conversationId, long readSeq) {
        return readStateService.acknowledge(userId, conversationId, readSeq);
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
