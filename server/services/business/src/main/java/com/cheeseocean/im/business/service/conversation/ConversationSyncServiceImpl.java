package com.cheeseocean.im.business.service.conversation;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.ConversationSyncService;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.dto.conversation.ConversationReadSnapshot;
import com.cheeseocean.im.common.api.dto.conversation.ReadSeqUpdate;
import com.cheeseocean.im.common.api.dto.conversation.PullMessages;
import com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SeqRangePage;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.core.business.repository.ConversationSequenceRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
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
    /** 单次多会话同步拉取总消息条数硬上限，超限时剩余会话标记 completed=false 交由客户端续拉。 */
    private static final int MAX_TOTAL_PULLED_MESSAGES = 1_000;
    /** 单次读快照允许冷回源扫描历史块精确重算未读的会话上限，防止重连风暴击穿 postmaster 与 Mongo。 */
    private static final int MAX_COLD_UNREAD_RECOUNTS_PER_CALL = 20;

    private final ConversationService conversationService;
    private final ConversationSequenceRepository conversationSequenceRepository;
    private final UserConversationSyncPointRepository syncPointRepository;
    private final ConversationStateStore conversationStateStore;
    private final ReadStateService readStateService;

    @DubboReference(check = false, retries = 0)
    private MessageHistoryQueryService messageHistoryQueryService;

    @Autowired
    public ConversationSyncServiceImpl(
            ConversationService conversationService,
            ConversationSequenceRepository conversationSequenceRepository,
            UserConversationSyncPointRepository syncPointRepository,
            ConversationStateStore conversationStateStore,
            ReadStateService readStateService) {
        this.conversationService = conversationService;
        this.conversationSequenceRepository = conversationSequenceRepository;
        this.syncPointRepository = syncPointRepository;
        this.conversationStateStore = conversationStateStore;
        this.readStateService = readStateService;
    }

    ConversationSyncServiceImpl(
            ConversationService conversationService,
            ConversationSequenceRepository conversationSequenceRepository,
            UserConversationSyncPointRepository syncPointRepository,
            ConversationStateStore conversationStateStore,
            MessageHistoryQueryService messageHistoryQueryService,
            ReadStateService readStateService) {
        this(conversationService, conversationSequenceRepository, syncPointRepository,
                conversationStateStore, readStateService);
        this.messageHistoryQueryService = messageHistoryQueryService;
    }

    @Override
    public Map<String, Long> getConversationMaxSeqs(String userId, List<String> conversationIds) {
        List<String> visibleConversationIds = resolveVisibleConversationIds(userId, conversationIds);
        if (visibleConversationIds.isEmpty()) {
            return new LinkedHashMap<>();
        }
        return resolveUserMaxSeqBatch(userId, visibleConversationIds);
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
        List<String> visibleList = resolveVisibleConversationIds(
                userId,
                ranges.stream()
                        .map(SeqRangeRequest::getConversationId)
                        .filter(Objects::nonNull)
                        .collect(java.util.stream.Collectors.toCollection(ArrayList::new))
        );
        Set<String> visibleIds = new LinkedHashSet<>(visibleList);
        Map<String, Long> maxSeqByConv = visibleList.isEmpty()
                ? Map.of()
                : resolveUserMaxSeqBatch(userId, visibleList);
        Map<String, Long> minSeqByConv = resolveUserMinSeqBatch(userId, visibleList);
        List<SeqRangeRequest> effectiveRanges = new ArrayList<>();
        Map<String, SeqRangeRequest> effectiveByConv = new LinkedHashMap<>();
        int plannedConversations = 0;
        for (SeqRangeRequest range : ranges) {
            if (range == null || isBlank(range.getConversationId())) {
                continue;
            }
            String conversationId = range.getConversationId();
            if (!visibleIds.contains(conversationId) || range.getBeginSeq() <= 0 || range.getEndSeq() < range.getBeginSeq()) {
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
            long minVisibleSeq = minSeqByConv.getOrDefault(conversationId, 0L);
            long effectiveBeginSeq = minVisibleSeq > 0L
                    ? Math.max(range.getBeginSeq(), minVisibleSeq + 1L)
                    : range.getBeginSeq();
            long maxVisibleSeq = maxSeqByConv.getOrDefault(conversationId, 0L);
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
            effectiveRanges.add(effective);
            effectiveByConv.put(conversationId, effective);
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
            SeqRangePage page = messageHistoryQueryService.pullMessagesPageBySeqRange(
                    conversationId,
                    effective.getBeginSeq(),
                    effective.getEndSeq(),
                    perConvLimit
            );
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
        List<String> visibleConversationIds = resolveVisibleConversationIds(userId, conversationIds);
        Map<String, ConversationReadSnapshot> snapshots = new LinkedHashMap<>();
        if (visibleConversationIds.isEmpty()) {
            return snapshots;
        }
        Map<String, Long> readSeqByConv = resolveReadSeqBatch(userId, visibleConversationIds);
        Map<String, Long> maxSeqByConv = resolveUserMaxSeqBatch(userId, visibleConversationIds);
        Map<String, Integer> hotUnreadByConv;
        if (visibleConversationIds.size() == 1) {
            String singleId = visibleConversationIds.get(0);
            Integer singleUnread = conversationStateStore.getUnreadOrNull(userId, singleId);
            hotUnreadByConv = singleUnread == null ? Map.of() : Map.of(singleId, singleUnread);
        } else {
            hotUnreadByConv = conversationStateStore.getUnreadOrNullBatch(userId, visibleConversationIds);
        }
        // 先收集需要冷回源精确统计的会话（最多 MAX_COLD_UNREAD_RECOUNTS_PER_CALL 条），多会话合并为单次批量 Dubbo RPC。
        List<SeqRangeRequest> coldRanges = new ArrayList<>();
        for (String conversationId : visibleConversationIds) {
            if (coldRanges.size() >= MAX_COLD_UNREAD_RECOUNTS_PER_CALL) {
                break;
            }
            if (hotUnreadByConv.get(conversationId) != null) {
                continue;
            }
            long readSeq = readSeqByConv.getOrDefault(conversationId, 0L);
            long maxSeq = maxSeqByConv.getOrDefault(conversationId, 0L);
            if (maxSeq > readSeq) {
                SeqRangeRequest range = new SeqRangeRequest();
                range.setConversationId(conversationId);
                range.setBeginSeq(readSeq);
                range.setEndSeq(maxSeq);
                coldRanges.add(range);
            }
        }
        Map<String, Long> batchColdUnread = resolveColdUnreadBatch(userId, coldRanges);

        int coldRecounts = 0;
        for (String conversationId : visibleConversationIds) {
            long readSeq = readSeqByConv.getOrDefault(conversationId, 0L);
            long maxSeq = maxSeqByConv.getOrDefault(conversationId, 0L);
            Integer hotUnread = hotUnreadByConv.get(conversationId);
            long unread;
            if (hotUnread != null) {
                unread = Math.max(0L, hotUnread);
            } else if (maxSeq <= readSeq) {
                conversationStateStore.warmUnreadState(userId, conversationId, maxSeq, readSeq, 0);
                unread = 0L;
            } else if (coldRecounts < MAX_COLD_UNREAD_RECOUNTS_PER_CALL) {
                coldRecounts++;
                Long exactFromBatch = batchColdUnread.get(conversationId);
                if (exactFromBatch != null) {
                    if (exactFromBatch >= 0L) {
                        int clamped = (int) Math.min(Integer.MAX_VALUE, exactFromBatch);
                        conversationStateStore.warmUnreadState(userId, conversationId, maxSeq, readSeq, clamped);
                        unread = exactFromBatch;
                    } else {
                        unread = Math.max(0L, conversationStateStore.getUnread(userId, conversationId));
                    }
                } else {
                    unread = resolveColdUnread(userId, conversationId, readSeq, maxSeq);
                }
            } else {
                // 超出单次冷回源预算时返回差值上界且不污染热缓存，避免重连风暴扫爆历史块。
                unread = Math.max(0L, maxSeq - readSeq);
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

    private long resolveColdUnread(String userId, String conversationId, long readSeq, long maxSeq) {
        if (messageHistoryQueryService != null) {
            long exact = messageHistoryQueryService.countUnreadMessages(conversationId, userId, readSeq, maxSeq);
            if (exact >= 0L) {
                int clamped = (int) Math.min(Integer.MAX_VALUE, exact);
                conversationStateStore.warmUnreadState(userId, conversationId, maxSeq, readSeq, clamped);
                return exact;
            }
        }
        return Math.max(0L, conversationStateStore.getUnread(userId, conversationId));
    }

    private Map<String, Long> resolveUserMaxSeqBatch(String userId, List<String> conversationIds) {
        if (conversationIds.size() == 1) {
            String convId = conversationIds.get(0);
            Map<String, Long> single = new LinkedHashMap<>(1);
            single.put(convId, resolveUserMaxSeq(userId, convId));
            return single;
        }
        Map<String, Long> hotUserMax = conversationStateStore.getUserMaxSeqBatch(userId, conversationIds);
        List<String> missUserMax = new ArrayList<>();
        for (String convId : conversationIds) {
            Long value = hotUserMax.get(convId);
            if (value == null || value <= 0L) {
                missUserMax.add(convId);
            }
        }
        Map<String, Long> hotConvMax = missUserMax.isEmpty()
                ? Map.of()
                : conversationStateStore.getConversationMaxSeqBatch(missUserMax);
        List<String> missBothHot = new ArrayList<>();
        for (String convId : missUserMax) {
            Long value = hotConvMax.get(convId);
            if (value == null || value <= 0L) {
                missBothHot.add(convId);
            }
        }
        Map<String, Long> persistedUserMax = new LinkedHashMap<>();
        if (!missBothHot.isEmpty() && syncPointRepository != null) {
            List<UserConversationSyncPoint> syncPoints = syncPointRepository.findByIds(userId, missBothHot);
            if (syncPoints != null) {
                for (UserConversationSyncPoint sp : syncPoints) {
                    if (sp != null && sp.getConversationId() != null && sp.getMaxSeq() > 0L) {
                        persistedUserMax.put(sp.getConversationId(), sp.getMaxSeq());
                    }
                }
            }
        }
        List<String> missSyncPoint = new ArrayList<>();
        for (String convId : missBothHot) {
            if (!persistedUserMax.containsKey(convId)) {
                missSyncPoint.add(convId);
            }
        }
        Map<String, Long> persistedConvMax = (!missSyncPoint.isEmpty() && conversationSequenceRepository != null)
                ? conversationSequenceRepository.getMaxSeqBatch(missSyncPoint)
                : Map.of();

        Map<String, Long> result = new LinkedHashMap<>(conversationIds.size());
        for (String convId : conversationIds) {
            Long hot = hotUserMax.get(convId);
            if (hot != null && hot > 0L) {
                result.put(convId, hot);
                continue;
            }
            Long convHot = hotConvMax.get(convId);
            if (convHot != null && convHot > 0L) {
                result.put(convId, convHot);
                continue;
            }
            Long spMax = persistedUserMax.get(convId);
            if (spMax != null && spMax > 0L) {
                result.put(convId, spMax);
                continue;
            }
            Long seqMax = persistedConvMax.get(convId);
            result.put(convId, seqMax != null && seqMax > 0L ? seqMax : 0L);
        }
        return result;
    }

    private Map<String, Long> resolveReadSeqBatch(String userId, List<String> conversationIds) {
        if (conversationIds.size() == 1) {
            String convId = conversationIds.get(0);
            Map<String, Long> single = new LinkedHashMap<>(1);
            single.put(convId, resolveReadSeq(userId, convId));
            return single;
        }
        Map<String, Long> hotRead = conversationStateStore.getUserReadSeqBatch(userId, conversationIds);
        List<String> missHot = new ArrayList<>();
        for (String convId : conversationIds) {
            if (!hotRead.containsKey(convId)) {
                missHot.add(convId);
            }
        }
        Map<String, Long> persistedRead = (!missHot.isEmpty() && syncPointRepository != null)
                ? syncPointRepository.getReadSeqMap(userId, missHot)
                : Map.of();
        Map<String, Long> result = new LinkedHashMap<>(conversationIds.size());
        for (String convId : conversationIds) {
            Long hot = hotRead.get(convId);
            if (hot != null) {
                result.put(convId, Math.max(0L, hot));
            } else {
                Long persisted = persistedRead == null ? null : persistedRead.get(convId);
                result.put(convId, persisted == null ? 0L : Math.max(0L, persisted));
            }
        }
        return result;
    }

    @Override
    public ReadSeqUpdate ackReadSeq(String userId, String conversationId, long readSeq) {
        return readStateService.acknowledge(userId, conversationId, readSeq);
    }

    private List<String> resolveVisibleConversationIds(String userId, List<String> requestedConversationIds) {
        if (isBlank(userId)) {
            return new ArrayList<>();
        }
        List<String> candidates = requestedConversationIds;
        if (candidates == null || candidates.isEmpty()) {
            candidates = conversationService.getConversationIds(userId);
        }
        if (candidates == null || candidates.isEmpty()) {
            return new ArrayList<>();
        }
        // ConversationService.getConversations 已按实时权限与群成员事实过滤可见集合，此处不再重复查询。
        List<UserConversation> conversations = conversationService.getConversations(userId, candidates);
        if (conversations == null || conversations.isEmpty()) {
            return new ArrayList<>();
        }
        List<String> visibleConversationIds = new ArrayList<>(conversations.size());
        for (UserConversation conversation : conversations) {
            if (conversation != null && !isBlank(conversation.getConversationId())) {
                visibleConversationIds.add(conversation.getConversationId());
            }
        }
        return visibleConversationIds;
    }

    private long resolveUserMaxSeq(String userId, String conversationId) {
        return ConversationSeqResolver.resolveUserMaxSeq(
                conversationStateStore, syncPointRepository, conversationSequenceRepository, userId, conversationId);
    }

    private long resolveReadSeq(String userId, String conversationId) {
        return ConversationSeqResolver.resolveReadSeq(
                conversationStateStore, syncPointRepository, userId, conversationId);
    }

    private Map<String, Long> resolveUserMinSeqBatch(String userId, List<String> conversationIds) {
        if (syncPointRepository == null || conversationIds == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        List<UserConversationSyncPoint> syncPoints = syncPointRepository.findByIds(userId, conversationIds);
        if (syncPoints == null || syncPoints.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> minSeqByConv = new LinkedHashMap<>(syncPoints.size());
        for (UserConversationSyncPoint sp : syncPoints) {
            if (sp != null && sp.getConversationId() != null && sp.getMinSeq() > 0L) {
                minSeqByConv.put(sp.getConversationId(), sp.getMinSeq());
            }
        }
        return minSeqByConv;
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
