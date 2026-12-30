package com.cheeseocean.im.postmaster.history;

import com.cheeseocean.im.common.api.dto.conversation.MemberVersionRange;
import com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest;
import com.cheeseocean.im.common.api.dto.message.HistoryMessage;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.PendingSendStatusItem;
import com.cheeseocean.im.common.api.dto.message.SeqRangePage;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.MessagePreviewType;
import com.cheeseocean.im.common.api.enums.MessageStatus;
import com.cheeseocean.im.common.api.exception.BusinessException;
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
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageMutation;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.cheeseocean.im.common.core.store.rejection.SendRejectionStore;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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
public class MessageHistoryQueryServiceImpl implements MessageHistoryQueryService {

    private static final int DEFAULT_HISTORY_LIMIT = 50;
    private static final int MAX_HISTORY_LIMIT = 200;
    static final int DEFAULT_PULL_LIMIT = 100;
    static final int MAX_PULL_LIMIT = 200;
    private static final int MAX_BATCH_UNREAD_RANGES = 50;
    static final int MAX_TOTAL_BATCH_UNREAD_RANGES = 500;
    private static final int MAX_BATCH_ATTACHMENTS = 50;
    private static final int MAX_PENDING_SEND_STATUS_IDS = 500;

    private final MessageHistoryRepository messageHistoryRepository;
    private final MessagePreviewResolver messagePreviewResolver;
    private final SendRejectionStore sendRejectionStore;

    @DubboReference(check = false)
    private ConversationPermissionService conversationPermissionService;

    @Autowired
    public MessageHistoryQueryServiceImpl(
            MessageHistoryRepository messageHistoryRepository,
            MessagePreviewResolver messagePreviewResolver,
            ObjectProvider<SendRejectionStore> sendRejectionStoreProvider) {
        this(
                messageHistoryRepository,
                messagePreviewResolver,
                sendRejectionStoreProvider == null ? null : sendRejectionStoreProvider.getIfAvailable());
    }

    public MessageHistoryQueryServiceImpl(
            MessageHistoryRepository messageHistoryRepository,
            MessagePreviewResolver messagePreviewResolver) {
        this(messageHistoryRepository, messagePreviewResolver, (SendRejectionStore) null);
    }

    public MessageHistoryQueryServiceImpl(
            MessageHistoryRepository messageHistoryRepository,
            MessagePreviewResolver messagePreviewResolver,
            SendRejectionStore sendRejectionStore) {
        this.messageHistoryRepository = messageHistoryRepository;
        this.messagePreviewResolver = messagePreviewResolver;
        this.sendRejectionStore = sendRejectionStore;
    }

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
        if (requests.size() > MAX_TOTAL_BATCH_UNREAD_RANGES) {
            throw new BusinessException(
                    ErrorCode.INVALID_PARAM,
                    "Batch max persisted seq query exceeds maximum size: " + MAX_TOTAL_BATCH_UNREAD_RANGES);
        }
        if (requests.size() <= MAX_BATCH_UNREAD_RANGES) {
            Map<String, Long> single = messageHistoryRepository.findMaxPersistedSeqBatch(requests);
            return single == null ? Map.of() : single;
        }
        Map<String, Long> merged = new LinkedHashMap<>(requests.size());
        for (int start = 0; start < requests.size(); start += MAX_BATCH_UNREAD_RANGES) {
            int end = Math.min(start + MAX_BATCH_UNREAD_RANGES, requests.size());
            Map<String, Long> chunkResult = messageHistoryRepository.findMaxPersistedSeqBatch(requests.subList(start, end));
            if (chunkResult != null && !chunkResult.isEmpty()) {
                merged.putAll(chunkResult);
            }
        }
        return merged;
    }

    @Override
    public List<PendingSendStatusItem> checkPendingSendStatus(
            String senderId,
            String conversationId,
            List<String> clientMsgIds) {
        if (senderId == null || senderId.isBlank()
                || conversationId == null || conversationId.isBlank()
                || clientMsgIds == null || clientMsgIds.isEmpty()) {
            return List.of();
        }
        Set<String> uniqueIds = new LinkedHashSet<>(clientMsgIds.size());
        for (String clientMsgId : clientMsgIds) {
            if (clientMsgId != null && !clientMsgId.isBlank()) {
                uniqueIds.add(clientMsgId);
            }
        }
        if (uniqueIds.isEmpty()) {
            return List.of();
        }
        if (uniqueIds.size() > MAX_PENDING_SEND_STATUS_IDS) {
            throw new BusinessException(
                    ErrorCode.INVALID_PARAM,
                    "Pending send status query exceeds maximum size: " + MAX_PENDING_SEND_STATUS_IDS);
        }
        List<MessageHistoryRepository.ClientMessageIdentity> identities = new ArrayList<>(uniqueIds.size());
        for (String clientMsgId : uniqueIds) {
            identities.add(new MessageHistoryRepository.ClientMessageIdentity(conversationId, senderId, clientMsgId));
        }
        Map<MessageHistoryRepository.ClientMessageIdentity, MessageIdMapping> mappings =
                messageHistoryRepository.findMappingsByClientIdentities(identities);
        List<String> unresolvedIds = new ArrayList<>();
        for (String clientMsgId : uniqueIds) {
            MessageHistoryRepository.ClientMessageIdentity identity =
                    new MessageHistoryRepository.ClientMessageIdentity(conversationId, senderId, clientMsgId);
            if (mappings == null || !mappings.containsKey(identity)) {
                unresolvedIds.add(clientMsgId);
            }
        }
        Map<String, SendRejectionStore.RejectionRecord> rejections = Map.of();
        if (!unresolvedIds.isEmpty() && sendRejectionStore != null) {
            Map<String, SendRejectionStore.RejectionRecord> loaded =
                    sendRejectionStore.findRejections(senderId, conversationId, unresolvedIds);
            if (loaded != null) {
                rejections = loaded;
            }
        }
        List<PendingSendStatusItem> results = new ArrayList<>(uniqueIds.size());
        for (String clientMsgId : uniqueIds) {
            MessageHistoryRepository.ClientMessageIdentity identity =
                    new MessageHistoryRepository.ClientMessageIdentity(conversationId, senderId, clientMsgId);
            MessageIdMapping mapping = mappings == null ? null : mappings.get(identity);
            if (mapping != null) {
                results.add(PendingSendStatusItem.committed(
                        clientMsgId,
                        mapping.getServerMsgId(),
                        mapping.getSeq() == null ? 0L : mapping.getSeq()));
                continue;
            }
            SendRejectionStore.RejectionRecord rejection = rejections.get(clientMsgId);
            if (rejection != null) {
                results.add(PendingSendStatusItem.rejected(
                        clientMsgId,
                        rejection.serverMsgId(),
                        rejection.errorCode(),
                        rejection.rejectedAt()));
                continue;
            }
            results.add(PendingSendStatusItem.pending(clientMsgId));
        }
        return results;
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
