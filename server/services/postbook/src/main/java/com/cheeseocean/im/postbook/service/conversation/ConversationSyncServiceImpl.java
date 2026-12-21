package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.ConversationSyncService;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.dto.conversation.ConversationReadSnapshot;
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
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
    /** 单次多会话同步拉取允许的最大会话数，避免单请求触发过量串行 RPC 与超过 Dubbo 帧上限。 */
    private static final int MAX_PULL_CONVERSATIONS_PER_CALL = 50;
    /** 单次多会话同步拉取总消息条数硬上限，防止单次 Dubbo 响应突破 8MB 帧上限，超限时剩余会话标记 completed=false 交由客户端续拉。 */
    private static final int MAX_TOTAL_PULLED_MESSAGES = 500;
    /** 单次读快照允许冷回源扫描历史块精确重算未读的会话上限，防止重连风暴击穿 postmaster 与 Mongo。 */
    private static final int MAX_COLD_UNREAD_RECOUNTS_PER_CALL = 20;

    private final ConversationService conversationService;
    private final ConversationStateStore conversationStateStore;
    private final ReadStateService readStateService;
    private final ConversationVisibilityResolver visibilityResolver;

    @DubboReference(check = false, retries = 0)
    private MessageHistoryQueryService messageHistoryQueryService;

    @Autowired
    public ConversationSyncServiceImpl(
            ConversationService conversationService,
            ConversationStateStore conversationStateStore,
            ReadStateService readStateService,
            ConversationVisibilityResolver visibilityResolver) {
        this.conversationService = conversationService;
        this.conversationStateStore = conversationStateStore;
        this.readStateService = readStateService;
        this.visibilityResolver = visibilityResolver;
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
            return response;
        }

        // 多会话优先合并为单次批量 Dubbo RPC，消除 50 路串行网络往返。
        Map<String, SeqRangePage> batchPages = effectiveRanges.size() > 1
                ? messageHistoryQueryService.pullMessagesPagesBatch(
                        effectiveRanges, effectiveLimit, MAX_TOTAL_PULLED_MESSAGES)
                : null;
        if (batchPages != null) {
            for (SeqRangeRequest effective : effectiveRanges) {
                String conversationId = effective.getConversationId();
                SeqRangePage page = batchPages.get(conversationId);
                if (page != null) {
                    List<Message> messages = page.getMessages() == null ? new ArrayList<>() : page.getMessages();
                    response.getMessagesByConversation().put(conversationId, messages);
                    response.getEndSeqByConversation().put(conversationId, page.getCoveredEndSeq());
                    response.getCompletedByConversation().put(conversationId, page.isCompleted());
                } else {
                    response.getMessagesByConversation().put(conversationId, new ArrayList<>());
                    response.getEndSeqByConversation().put(conversationId, Math.max(0L, effective.getBeginSeq() - 1L));
                    response.getCompletedByConversation().put(conversationId, Boolean.FALSE);
                }
            }
            return response;
        }

        int totalPulledMessages = 0;
        for (SeqRangeRequest effective : effectiveRanges) {
            String conversationId = effective.getConversationId();
            if (totalPulledMessages >= MAX_TOTAL_PULLED_MESSAGES) {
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
            List<Message> messages;
            long returnedEndSeq;
            boolean completed;
            if (page != null) {
                messages = page.getMessages() == null ? new ArrayList<>() : page.getMessages();
                returnedEndSeq = page.getCoveredEndSeq();
                completed = page.isCompleted();
            } else {
                messages = messageHistoryQueryService.pullMessagesBySeqRange(
                        conversationId,
                        effective.getBeginSeq(),
                        effective.getEndSeq(),
                        perConvLimit
                );
                if (messages == null) {
                    messages = new ArrayList<>();
                }
                returnedEndSeq = messages.isEmpty()
                        ? Math.max(0L, effective.getBeginSeq() - 1L)
                        : messages.get(messages.size() - 1).getSeq();
                completed = returnedEndSeq >= effective.getEndSeq() || messages.size() < perConvLimit;
            }

            totalPulledMessages += messages.size();
            response.getMessagesByConversation().put(conversationId, messages);
            response.getEndSeqByConversation().put(conversationId, returnedEndSeq);
            response.getCompletedByConversation().put(conversationId, completed);
        }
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
            }
        }
        Map<String, Long> batchColdUnread = resolveColdUnreadBatch(userId, coldRanges);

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
            if (hotUnread != null) {
                unread = Math.max(0L, hotUnread);
            } else if (maxSeq <= effectiveAfterSeq) {
                if (!isSuperGroup) {
                    conversationStateStore.warmUnreadState(userId, conversationId, maxSeq, readSeq, 0);
                }
                unread = 0L;
            } else if (coldRecounts < MAX_COLD_UNREAD_RECOUNTS_PER_CALL) {
                coldRecounts++;
                Long exactFromBatch = batchColdUnread.get(conversationId);
                if (exactFromBatch != null) {
                    if (exactFromBatch >= 0L) {
                        if (!isSuperGroup) {
                            int clamped = (int) Math.min(Integer.MAX_VALUE, exactFromBatch);
                            conversationStateStore.warmUnreadState(userId, conversationId, maxSeq, readSeq, clamped);
                        }
                        unread = exactFromBatch;
                    } else {
                        unread = isSuperGroup
                                ? Math.max(0L, maxSeq - effectiveAfterSeq)
                                : Math.max(0L, conversationStateStore.getUnread(userId, conversationId));
                    }
                } else {
                    unread = resolveColdUnread(
                            userId,
                            conversationId,
                            readSeq,
                            effectiveAfterSeq,
                            maxSeq,
                            visible.visibleVersionRanges(),
                            isSuperGroup);
                }
            } else {
                // 超出单次冷回源预算时返回差值上界且不污染热缓存，避免重连风暴扫爆历史块。
                unread = Math.max(0L, maxSeq - effectiveAfterSeq);
            }

            ConversationReadSnapshot snapshot = new ConversationReadSnapshot();
            snapshot.setConversationId(conversationId);
            snapshot.setReadSeq(readSeq);
            snapshot.setMaxSeq(maxSeq);
            snapshot.setUnreadCount(unread);
            snapshots.put(conversationId, snapshot);
        }
        return snapshots;
    }

    private Map<String, Long> resolveColdUnreadBatch(String userId, List<SeqRangeRequest> coldRanges) {
        if (messageHistoryQueryService == null || coldRanges.size() <= 1) {
            return Map.of();
        }
        Map<String, Long> result = messageHistoryQueryService.countUnreadMessagesBatch(userId, coldRanges);
        return result == null ? Map.of() : result;
    }

    private long resolveColdUnread(
            String userId,
            String conversationId,
            long readSeq,
            long effectiveAfterSeq,
            long maxSeq,
            List<MemberVersionRange> visibleVersionRanges,
            boolean isSuperGroup) {
        if (messageHistoryQueryService != null) {
            long exact = visibleVersionRanges == null
                    ? messageHistoryQueryService.countUnreadMessages(conversationId, userId, effectiveAfterSeq, maxSeq)
                    : messageHistoryQueryService.countUnreadMessages(
                            conversationId, userId, effectiveAfterSeq, maxSeq, visibleVersionRanges);
            if (exact >= 0L) {
                if (!isSuperGroup) {
                    int clamped = (int) Math.min(Integer.MAX_VALUE, exact);
                    conversationStateStore.warmUnreadState(userId, conversationId, maxSeq, readSeq, clamped);
                }
                return exact;
            }
        }
        if (isSuperGroup) {
            return Math.max(0L, maxSeq - effectiveAfterSeq);
        }
        return Math.max(0L, conversationStateStore.getUnread(userId, conversationId));
    }

    @Override
    public ReadSeqUpdate ackReadSeq(String userId, String conversationId, long readSeq) {
        return readStateService.acknowledge(userId, conversationId, readSeq);
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
