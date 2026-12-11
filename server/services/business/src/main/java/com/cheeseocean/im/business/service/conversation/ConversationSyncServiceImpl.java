package com.cheeseocean.im.business.service.conversation;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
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

    private final ConversationService conversationService;
    private final ConversationSequenceRepository conversationSequenceRepository;
    private final UserConversationSyncPointRepository syncPointRepository;
    private final ConversationStateStore conversationStateStore;
    private final ReadStateService readStateService;

    @DubboReference(check = false)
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
        Map<String, Long> result = new LinkedHashMap<>();
        for (String conversationId : visibleConversationIds) {
            result.put(conversationId, resolveUserMaxSeq(userId, conversationId));
        }
        return result;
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
        Set<String> visibleIds = new LinkedHashSet<>(resolveVisibleConversationIds(
                userId,
                ranges.stream()
                        .map(SeqRangeRequest::getConversationId)
                        .filter(Objects::nonNull)
                        .collect(java.util.stream.Collectors.toCollection(ArrayList::new))
        ));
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
            long maxVisibleSeq = resolveUserMaxSeq(userId, conversationId);
            long effectiveEndSeq = Math.min(range.getEndSeq(), maxVisibleSeq);
            if (effectiveEndSeq < range.getBeginSeq()) {
                response.getMessagesByConversation().put(conversationId, new ArrayList<>());
                response.getEndSeqByConversation().put(conversationId, Math.max(0L, range.getBeginSeq() - 1L));
                response.getCompletedByConversation().put(conversationId, Boolean.TRUE);
                continue;
            }

            SeqRangePage page = messageHistoryQueryService.pullMessagesPageBySeqRange(
                    conversationId,
                    range.getBeginSeq(),
                    effectiveEndSeq,
                    effectiveLimit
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
                        range.getBeginSeq(),
                        effectiveEndSeq,
                        effectiveLimit
                );
                if (messages == null) {
                    messages = new ArrayList<>();
                }
                returnedEndSeq = messages.isEmpty()
                        ? Math.max(0L, range.getBeginSeq() - 1L)
                        : messages.get(messages.size() - 1).getSeq();
                completed = returnedEndSeq >= effectiveEndSeq || messages.size() < effectiveLimit;
            }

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
        for (String conversationId : visibleConversationIds) {
            long readSeq = resolveReadSeq(userId, conversationId);
            long maxSeq = resolveUserMaxSeq(userId, conversationId);
            long unread = resolveExactUnread(userId, conversationId, readSeq, maxSeq);

            ConversationReadSnapshot snapshot = new ConversationReadSnapshot();
            snapshot.setConversationId(conversationId);
            snapshot.setReadSeq(readSeq);
            snapshot.setMaxSeq(maxSeq);
            snapshot.setUnreadCount(unread);
            snapshots.put(conversationId, snapshot);
        }
        return snapshots;
    }

    private long resolveExactUnread(String userId, String conversationId, long readSeq, long maxSeq) {
        Integer hotUnread = conversationStateStore.getUnreadOrNull(userId, conversationId);
        if (hotUnread != null) {
            return Math.max(0L, hotUnread);
        }
        if (maxSeq <= readSeq) {
            conversationStateStore.warmUnreadState(userId, conversationId, maxSeq, readSeq, 0);
            return 0L;
        }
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

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
