package com.cheeseocean.im.postmaster.history;

import com.cheeseocean.im.common.api.dto.conversation.MemberVersionRange;
import com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest;
import com.cheeseocean.im.common.api.dto.message.HistoryMessage;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SeqRangePage;
import com.cheeseocean.im.common.api.enums.MessagePreviewType;
import com.cheeseocean.im.common.api.enums.MessageStatus;
import com.cheeseocean.im.common.api.message.AttachmentAccessInfo;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.api.permission.ConversationPermissionRequest;
import com.cheeseocean.im.common.api.permission.ConversationPermissionService;
import com.cheeseocean.im.common.api.permission.PermissionCheckResult;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.MessagePullBudget;
import com.cheeseocean.im.common.core.history.MessageSlotSnapshotSupport;
import com.cheeseocean.im.common.core.history.model.AttachmentMetadata;
import com.cheeseocean.im.common.core.history.model.MessageMutation;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import lombok.RequiredArgsConstructor;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 历史消息查询服务，归口于 {@code postmaster} 与历史块写入同源。
 *
 * @author xxxcrel
 */
@Service
@DubboService
@RequiredArgsConstructor
public class MessageHistoryQueryServiceImpl implements MessageHistoryQueryService {

    private static final int DEFAULT_HISTORY_LIMIT = 50;
    private static final int MAX_HISTORY_LIMIT = 200;
    static final int DEFAULT_PULL_LIMIT = 100;
    static final int MAX_PULL_LIMIT = 200;
    private static final int MAX_BATCH_UNREAD_RANGES = 50;
    private static final int MAX_BATCH_ATTACHMENTS = 50;

    private final MessageHistoryRepository messageHistoryRepository;
    private final MessagePreviewResolver messagePreviewResolver;

    @DubboReference(check = false)
    private ConversationPermissionService conversationPermissionService;

    /**
     * 读取最近一页历史消息。
     */
    @Override
    public List<HistoryMessage> getConversationMessages(SessionPrincipal session, String conversationId, int limit) {
        PermissionCheckResult permission = checkPermission(session, conversationId);
        if (permission == null || !permission.isAllowed()) {
            return new ArrayList<>();
        }
        List<MemberVersionRange> versionRanges = permission.getVisibleVersionRanges();
        if (versionRanges != null && versionRanges.isEmpty()) {
            return new ArrayList<>();
        }
        int effectiveLimit = effectiveHistoryLimit(limit);
        long minSeq = Math.max(0L, permission.getMinSeq());
        List<MessageSlot> fetched = (minSeq > 0L || versionRanges != null)
                ? messageHistoryRepository.findRecentMessages(conversationId, effectiveLimit, minSeq, versionRanges)
                : messageHistoryRepository.findRecentMessages(conversationId, effectiveLimit);
        List<MessageSlot> slots = new ArrayList<>();
        if (fetched != null) {
            for (MessageSlot slot : fetched) {
                if (slot != null) {
                    slots.add(slot);
                }
            }
        }
        slots.sort(Comparator.comparing(MessageSlot::getSeq, Comparator.nullsLast(Long::compareTo)).reversed());
        Map<String, MessageMutation> mutations = findRevokedMutations(
                slots.stream().map(MessageSlot::getServerMsgId).toList());

        List<HistoryMessage> responses = new ArrayList<>();
        for (MessageSlot slot : slots) {
            responses.add(toHistoryMessage(slot, session.getUserId(), mutations.get(slot.getServerMsgId())));
            if (responses.size() >= effectiveLimit) {
                break;
            }
        }
        return responses;
    }

    /**
     * 按 seq 区间读取消息，用于断线重连和 gap repair（调用方必须独立授权）。
     */
    @Override
    public List<Message> pullMessagesBySeqRange(String conversationId, long beginSeq, long endSeq, int limit) {
        return pullMessagesPageBySeqRange(conversationId, beginSeq, endSeq, limit).getMessages();
    }

    @Override
    public Map<String, SeqRangePage> pullMessagesPagesBatch(
            List<SeqRangeRequest> ranges,
            int limitPerConversation,
            int maxTotalMessages,
            int maxTotalBytes) {
        if (ranges == null || ranges.isEmpty()) {
            return Map.of();
        }
        MessagePullBudget.Tracker tracker = new MessagePullBudget.Tracker(maxTotalMessages, maxTotalBytes);
        Map<String, SeqRangePage> results = new LinkedHashMap<>(ranges.size());
        for (SeqRangeRequest range : ranges) {
            if (range == null || range.getConversationId() == null || range.getConversationId().isBlank()) {
                continue;
            }
            if (tracker.isExhaustedBeforeConversation()) {
                results.put(range.getConversationId(), MessagePullBudget.deferredPage(range.getBeginSeq()));
                continue;
            }
            int perConvLimit = Math.min(effectivePullLimit(limitPerConversation), tracker.remainingMessageBudget());
            SeqRangePage page = pullMessagesPageBySeqRange(
                    range.getConversationId(),
                    range.getBeginSeq(),
                    range.getEndSeq(),
                    perConvLimit,
                    range.getVisibleVersionRanges());
            MessagePullBudget.FitResult fit = tracker.fit(
                    page.getMessages(),
                    range.getBeginSeq(),
                    page.getCoveredEndSeq(),
                    page.isCompleted());
            if (fit.truncatedByBytes()) {
                page.setMessages(fit.messages());
                page.setCoveredEndSeq(fit.coveredEndSeq());
                page.setNextBeginSeq(fit.nextBeginSeq());
                page.setCompleted(fit.completed());
            }
            results.put(range.getConversationId(), page);
        }
        return results;
    }

    @Override
    public SeqRangePage pullMessagesPageBySeqRange(String conversationId, long beginSeq, long endSeq, int limit) {
        return pullMessagesPageBySeqRange(conversationId, beginSeq, endSeq, limit, null);
    }

    @Override
    public SeqRangePage pullMessagesPageBySeqRange(
            String conversationId,
            long beginSeq,
            long endSeq,
            int limit,
            List<MemberVersionRange> visibleVersionRanges) {
        SeqRangePage page = new SeqRangePage();
        if (conversationId == null || conversationId.isBlank()
                || beginSeq <= 0L || endSeq <= 0L || endSeq < beginSeq) {
            long covered = Math.max(0L, beginSeq - 1L);
            page.setMessages(new ArrayList<>());
            page.setCoveredEndSeq(covered);
            page.setNextBeginSeq(Math.max(1L, beginSeq));
            page.setCompleted(true);
            return page;
        }
        if (visibleVersionRanges != null && visibleVersionRanges.isEmpty()) {
            long covered = Math.max(0L, beginSeq - 1L);
            page.setMessages(new ArrayList<>());
            page.setCoveredEndSeq(covered);
            page.setNextBeginSeq(Math.max(1L, beginSeq));
            page.setCompleted(true);
            return page;
        }

        // 从同一历史存储读取已提交 max_seq 作为一致读视图上界，避免快缓存越过慢从库或未提交消息尾段。
        long committedMaxSeq = Math.max(0L, messageHistoryRepository.findCommittedMaxSeq(conversationId));
        boolean clampedByCommittedSeq = endSeq > committedMaxSeq;
        long queryEndSeq = clampedByCommittedSeq ? committedMaxSeq : endSeq;
        if (queryEndSeq < beginSeq) {
            long covered = Math.max(0L, beginSeq - 1L);
            page.setMessages(new ArrayList<>());
            page.setCoveredEndSeq(covered);
            page.setNextBeginSeq(beginSeq);
            page.setCompleted(false);
            page.setScannedBlocks(0);
            return page;
        }

        int effectiveLimit = effectivePullLimit(limit);
        MessageHistoryRepository.MessageRangeSlice slice = visibleVersionRanges == null
                ? messageHistoryRepository.findMessagesBySeqRange(conversationId, beginSeq, queryEndSeq, effectiveLimit)
                : messageHistoryRepository.findMessagesBySeqRange(
                        conversationId, beginSeq, queryEndSeq, effectiveLimit, visibleVersionRanges);
        if (slice == null) {
            throw new IllegalStateException("History repository returned null range slice: conversationId=" + conversationId);
        }
        List<MessageSlot> slots = slice.messages() == null ? List.of() : slice.messages();
        List<Message> messages = new ArrayList<>(Math.min(slots.size(), effectiveLimit));
        boolean truncatedByLimit = false;
        for (MessageSlot slot : slots) {
            if (slot == null || slot.getSeq() == null) {
                continue;
            }
            long seq = slot.getSeq();
            if (seq < beginSeq || seq > queryEndSeq) {
                continue;
            }
            if (messages.size() >= effectiveLimit) {
                truncatedByLimit = true;
                break;
            }
            messages.add(toMessage(slot));
        }

        long coveredEndSeq;
        boolean completed;
        if (truncatedByLimit && !messages.isEmpty()) {
            coveredEndSeq = messages.get(messages.size() - 1).getSeq();
            completed = false;
        } else {
            coveredEndSeq = Math.min(queryEndSeq, Math.max(beginSeq - 1L, slice.coveredEndSeq()));
            completed = !clampedByCommittedSeq && slice.completed() && coveredEndSeq >= endSeq;
        }
        applyMutations(messages);
        page.setMessages(messages);
        page.setCoveredEndSeq(coveredEndSeq);
        page.setNextBeginSeq(coveredEndSeq + 1L);
        page.setCompleted(completed);
        page.setScannedBlocks(Math.max(0, slice.scannedUnits()));
        return page;
    }

    @Override
    public long countUnreadMessages(String conversationId, String readerUserId, long afterSeq, long upToSeq) {
        return countUnreadMessages(conversationId, readerUserId, afterSeq, upToSeq, null);
    }

    @Override
    public long countUnreadMessages(
            String conversationId,
            String readerUserId,
            long afterSeq,
            long upToSeq,
            List<MemberVersionRange> visibleVersionRanges) {
        if (conversationId == null || conversationId.isBlank()
                || readerUserId == null || readerUserId.isBlank()
                || upToSeq <= afterSeq) {
            return 0L;
        }
        if (visibleVersionRanges != null && visibleVersionRanges.isEmpty()) {
            return 0L;
        }
        long count = visibleVersionRanges == null
                ? messageHistoryRepository.countUnreadMessages(conversationId, readerUserId, afterSeq, upToSeq)
                : messageHistoryRepository.countUnreadMessages(
                        conversationId, readerUserId, afterSeq, upToSeq, visibleVersionRanges);
        return Math.max(0L, count);
    }

    @Override
    public Map<String, Long> countUnreadMessagesBatch(String readerUserId, List<SeqRangeRequest> ranges) {
        if (readerUserId == null || readerUserId.isBlank() || ranges == null || ranges.isEmpty()) {
            return Map.of();
        }
        int limit = Math.min(ranges.size(), MAX_BATCH_UNREAD_RANGES);
        List<SeqRangeRequest> bounded = ranges.size() > limit ? ranges.subList(0, limit) : ranges;
        Map<String, Long> results = new LinkedHashMap<>(bounded.size());
        List<SeqRangeRequest> validRanges = new ArrayList<>(bounded.size());
        for (SeqRangeRequest range : bounded) {
            if (range == null || range.getConversationId() == null || range.getConversationId().isBlank()) {
                continue;
            }
            results.putIfAbsent(range.getConversationId(), 0L);
            if (range.getEndSeq() <= range.getBeginSeq()) {
                continue;
            }
            if (range.getVisibleVersionRanges() != null && range.getVisibleVersionRanges().isEmpty()) {
                continue;
            }
            validRanges.add(range);
        }
        if (validRanges.isEmpty()) {
            return results;
        }
        if (validRanges.size() == 1) {
            SeqRangeRequest single = validRanges.get(0);
            results.put(
                    single.getConversationId(),
                    countUnreadMessages(
                            single.getConversationId(),
                            readerUserId,
                            single.getBeginSeq(),
                            single.getEndSeq(),
                            single.getVisibleVersionRanges()));
            return results;
        }
        Map<String, Long> repoBatch = messageHistoryRepository.countUnreadMessagesBatch(readerUserId, validRanges);
        if (repoBatch != null) {
            for (SeqRangeRequest range : validRanges) {
                Long count = repoBatch.get(range.getConversationId());
                results.put(range.getConversationId(), count == null ? 0L : Math.max(0L, count));
            }
        }
        return results;
    }

    @Override
    public long findMaxPersistedSeq(String conversationId, List<MemberVersionRange> visibleVersionRanges) {
        if (conversationId == null || conversationId.isBlank()) {
            return 0L;
        }
        if (visibleVersionRanges != null && visibleVersionRanges.isEmpty()) {
            return 0L;
        }
        return Math.max(0L, messageHistoryRepository.findMaxPersistedSeq(conversationId, visibleVersionRanges));
    }

    @Override
    public Map<String, Long> findMaxPersistedSeqBatch(List<SeqRangeRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            return Map.of();
        }
        int limit = Math.min(requests.size(), MAX_BATCH_UNREAD_RANGES);
        List<SeqRangeRequest> bounded = requests.size() > limit ? requests.subList(0, limit) : requests;
        return messageHistoryRepository.findMaxPersistedSeqBatch(bounded);
    }

    private int effectiveHistoryLimit(int limit) {
        if (limit <= 0) {
            return DEFAULT_HISTORY_LIMIT;
        }
        return Math.min(limit, MAX_HISTORY_LIMIT);
    }

    private int effectivePullLimit(int limit) {
        if (limit <= 0) {
            return DEFAULT_PULL_LIMIT;
        }
        return Math.min(limit, MAX_PULL_LIMIT);
    }

    private HistoryMessage toHistoryMessage(
            MessageSlot slot,
            String viewerUserId,
            MessageMutation mutation) {
        MessagePreviewResolver.Preview preview = messagePreviewResolver.resolve(slot, viewerUserId);
        HistoryMessage response = new HistoryMessage();
        response.setSequence(slot.getSeq());
        response.setServerMsgId(slot.getServerMsgId());
        response.setSenderId(slot.getSenderId());
        response.setSenderName(slot.getSenderName() == null ? slot.getSenderId() : slot.getSenderName());
        response.setContent(preview.text());
        response.setPreviewType(preview.type());
        response.setSendTime(slot.getSendTime());
        if (mutation != null) {
            response.setRevoked(true);
            response.setContent("消息已撤回");
            response.setPreviewType(MessagePreviewType.REVOKE);
            response.setRevokeOperatorUserId(mutation.getOperatorUserId());
            response.setRevokeOperatorName(mutation.getOperatorName());
            response.setRevokedAt(mutation.getCreatedAt() == null ? null : mutation.getCreatedAt().toEpochMilli());
            response.setMutationVersion(mutation.getMutationVersion());
        }
        return response;
    }

    private void applyMutations(List<Message> messages) {
        Map<String, MessageMutation> mutations = findRevokedMutations(
                messages.stream().map(Message::getServerMsgId).toList());
        for (Message message : messages) {
            MessageMutation mutation = mutations.get(message.getServerMsgId());
            if (mutation == null) {
                continue;
            }
            message.setStatus(MessageStatus.REVOKED);
            message.setContent(null);
            Map<String, String> attributes = message.getAttributes() == null
                    ? new LinkedHashMap<>() : new LinkedHashMap<>(message.getAttributes());
            attributes.put("mutationType", "REVOKED");
            attributes.put("mutationVersion", String.valueOf(mutation.getMutationVersion()));
            attributes.put("revokedAt", String.valueOf(mutation.getCreatedAt()));
            attributes.put("operatorUserId", Objects.toString(mutation.getOperatorUserId(), ""));
            message.setAttributes(attributes);
        }
    }

    private Map<String, MessageMutation> findRevokedMutations(List<String> serverMsgIds) {
        Set<String> ids = new HashSet<>();
        for (String serverMsgId : serverMsgIds) {
            if (serverMsgId != null && !serverMsgId.isBlank()) {
                ids.add(serverMsgId + ":REVOKED");
            }
        }
        if (ids.isEmpty()) {
            return Map.of();
        }
        List<MessageMutation> mutations = messageHistoryRepository.findRevokedMutations(serverMsgIds);
        Map<String, MessageMutation> byServerMsgId = new HashMap<>();
        for (MessageMutation mutation : mutations) {
            if (mutation != null && mutation.getServerMsgId() != null) {
                byServerMsgId.put(mutation.getServerMsgId(), mutation);
            }
        }
        return byServerMsgId;
    }

    private Message toMessage(MessageSlot slot) {
        return MessageSlotSnapshotSupport.toMessage(slot);
    }

    private PermissionCheckResult checkPermission(SessionPrincipal session, String conversationId) {
        if (session == null || session.getUserId() == null || session.getUserId().isBlank()
                || conversationId == null || conversationId.isBlank()) {
            return null;
        }
        if (conversationPermissionService == null) {
            return null;
        }
        ConversationPermissionRequest request = new ConversationPermissionRequest();
        request.setTenantId(session.getTenantId());
        request.setUserId(session.getUserId());
        request.setConversationId(conversationId);
        try {
            return conversationPermissionService.check(request);
        } catch (RuntimeException ignored) {
            // 退出群后 provider 故障不能复用过去的 allow；授权不可用即拒绝读取。
            return null;
        }
    }

    @Override
    public Map<String, AttachmentAccessInfo> findAttachmentAccessInfos(Collection<String> attachmentIds) {
        if (attachmentIds == null || attachmentIds.isEmpty()) {
            return Map.of();
        }
        List<String> bounded = attachmentIds.stream()
                .filter(id -> id != null && !id.isBlank())
                .map(String::trim)
                .distinct()
                .limit(MAX_BATCH_ATTACHMENTS)
                .toList();
        if (bounded.isEmpty()) {
            return Map.of();
        }
        Map<String, AttachmentMetadata> metadataMap = messageHistoryRepository.findAttachmentMetadataBatch(bounded);
        if (metadataMap == null || metadataMap.isEmpty()) {
            return Map.of();
        }
        List<String> serverMsgIds = bounded.stream()
                .map(metadataMap::get)
                .filter(meta -> meta != null && meta.getServerMsgId() != null && !meta.getServerMsgId().isBlank())
                .map(AttachmentMetadata::getServerMsgId)
                .distinct()
                .toList();
        Set<String> revokedMsgIds = new HashSet<>();
        if (!serverMsgIds.isEmpty()) {
            List<MessageMutation> revoked = messageHistoryRepository.findRevokedMutations(serverMsgIds);
            if (revoked != null) {
                for (MessageMutation mutation : revoked) {
                    if (mutation != null && mutation.getServerMsgId() != null) {
                        revokedMsgIds.add(mutation.getServerMsgId());
                    }
                }
            }
        }
        Map<String, AttachmentAccessInfo> results = new LinkedHashMap<>(metadataMap.size());
        for (Map.Entry<String, AttachmentMetadata> entry : metadataMap.entrySet()) {
            AttachmentMetadata meta = entry.getValue();
            if (meta == null) {
                continue;
            }
            AttachmentAccessInfo info = new AttachmentAccessInfo();
            info.setAttachmentId(meta.getId());
            info.setConversationId(meta.getConversationId());
            info.setServerMsgId(meta.getServerMsgId());
            info.setSenderId(meta.getSenderId());
            info.setContentType(meta.getContentType());
            info.setRevoked(meta.getServerMsgId() != null && revokedMsgIds.contains(meta.getServerMsgId()));
            results.put(entry.getKey(), info);
        }
        return results;
    }
}
