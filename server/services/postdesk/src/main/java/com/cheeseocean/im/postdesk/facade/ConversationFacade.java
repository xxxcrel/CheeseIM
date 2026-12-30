package com.cheeseocean.im.postdesk.facade;

import com.cheeseocean.im.postdesk.model.request.BatchGetConversationsRequest;
import com.cheeseocean.im.postdesk.model.request.PullMessagesRequest;
import com.cheeseocean.im.postdesk.model.request.RevokeMessageRequest;
import com.cheeseocean.im.postdesk.model.request.SeqRangeItemRequest;
import com.cheeseocean.im.postdesk.model.request.GetConversationRequest;
import com.cheeseocean.im.postdesk.model.request.ListConversationMessagesRequest;
import com.cheeseocean.im.postdesk.model.request.ListConversationsRequest;
import com.cheeseocean.im.postdesk.model.request.PendingSendStatusRequest;
import com.cheeseocean.im.postdesk.model.request.SetConversationsRequest;
import com.cheeseocean.im.postdesk.model.request.AckReadSeqRequest;
import com.cheeseocean.im.postdesk.model.response.ConversationIdsHashResponse;
import com.cheeseocean.im.postdesk.model.response.ConversationIdsResponse;
import com.cheeseocean.im.postdesk.model.response.ConversationIncrementalSyncResponse;
import com.cheeseocean.im.postdesk.model.response.ConversationControlEventSyncResponse;
import com.cheeseocean.im.postdesk.model.response.ConversationMaxSeqPageResponse;
import com.cheeseocean.im.postdesk.model.response.ConversationMaxSeqResponse;
import com.cheeseocean.im.postdesk.model.response.ConversationReadSnapshotPageResponse;
import com.cheeseocean.im.postdesk.model.response.ConversationReadSnapshotResponse;
import com.cheeseocean.im.postdesk.model.response.ConversationResponse;
import com.cheeseocean.im.postdesk.model.response.HistoryMessageResponse;
import com.cheeseocean.im.postdesk.model.response.MessageMutationResponse;
import com.cheeseocean.im.postdesk.model.response.MessageMutationSyncResponse;
import com.cheeseocean.im.postdesk.model.response.PendingSendStatusItemResponse;
import com.cheeseocean.im.postdesk.model.response.PendingSendStatusResponse;
import com.cheeseocean.im.postdesk.model.response.PullMessagesResponse;
import com.cheeseocean.im.postdesk.model.response.PulledConversationMessagesResponse;
import com.cheeseocean.im.postdesk.model.response.SyncMessageResponse;
import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.ConversationSyncService;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.dto.conversation.ConversationIncrementalSyncResult;
import com.cheeseocean.im.common.api.dto.conversation.ConversationMaxSeqPage;
import com.cheeseocean.im.common.api.dto.conversation.ConversationReadSnapshot;
import com.cheeseocean.im.common.api.dto.conversation.ConversationReadSnapshotPage;
import com.cheeseocean.im.common.api.dto.conversation.PullMessages;
import com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageMutationResult;
import com.cheeseocean.im.common.api.dto.message.MessageMutationSyncResult;
import com.cheeseocean.im.common.api.dto.message.PendingSendStatusItem;
import com.cheeseocean.im.common.api.group.GroupMembershipQueryService;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.api.message.MessageMutationService;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.api.user.UserInfoService;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * 会话 HTTP facade，负责处理登录态解析和 HTTP 查询编排。
 *
 * @author xxxcrel
 */
@Service
public class ConversationFacade {

    private static final int MAX_EXPLICIT_CONVERSATION_IDS = 200;
    private static final int MAX_PAGED_EXPLICIT_CONVERSATION_IDS = 1_000;
    private static final int MAX_PULL_RANGES_PER_REQUEST = 200;
    private static final int DEFAULT_SYNC_PAGE_LIMIT = 50;
    private static final int MAX_SYNC_PAGE_LIMIT = 200;

    private final ConversationService conversationService;
    private final ConversationSyncService conversationSyncService;
    private final ReadStateService readStateService;
    private final MessageHistoryQueryService messageHistoryQueryService;
    private final ConversationDisplayEnricher displayEnricher;
    private final MessageMutationService messageMutationService;

    /** 所有远程依赖由 consumer 配置提供，纯构造器也可直接注入测试替身。 */
    public ConversationFacade(
            ConversationService conversationService,
            ConversationSyncService conversationSyncService,
            ReadStateService readStateService,
            MessageHistoryQueryService messageHistoryQueryService,
            UserInfoService userInfoService,
            GroupMembershipQueryService groupMembershipQueryService,
            MessageMutationService messageMutationService) {
        this.conversationService = conversationService;
        this.conversationSyncService = conversationSyncService;
        this.readStateService = readStateService;
        this.messageHistoryQueryService = messageHistoryQueryService;
        this.displayEnricher = new ConversationDisplayEnricher(userInfoService, groupMembershipQueryService);
        this.messageMutationService = messageMutationService;
    }

    public List<ConversationResponse> listConversations(SessionPrincipal session, ListConversationsRequest request) {
        int effectiveLimit = Math.min(500, Math.max(1, request.getLimit()));
        List<UserConversation> selected = safeConversations(conversationService.getAllConversations(session.getUserId())).stream()
                .filter(conversation -> conversation != null && conversation.getConversationId() != null)
                .sorted(Comparator.comparingLong(ConversationFacade::sortTime).reversed())
                .limit(effectiveLimit)
                .toList();
        return toConversationResponses(session.getUserId(), selected);
    }

    public List<ConversationResponse> getAllConversations(SessionPrincipal session) {
        return toConversationResponses(
                session.getUserId(),
                safeConversations(conversationService.getAllConversations(session.getUserId())));
    }

    public ConversationResponse getConversation(SessionPrincipal session, GetConversationRequest request) {
        UserConversation conversation = conversationService.getConversation(session.getUserId(), request.getConversationId());
        return displayEnricher.toConversationResponse(session.getUserId(), conversation);
    }

    public List<ConversationResponse> getConversations(SessionPrincipal session, BatchGetConversationsRequest request) {
        List<String> requestedIds = request.getConversationIds();
        if (requestedIds != null && requestedIds.size() > 200) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        return toConversationResponses(
                session.getUserId(),
                safeConversations(conversationService.getConversations(session.getUserId(), requestedIds)));
    }

    public ConversationIdsResponse getConversationIds(SessionPrincipal session) {
        ConversationIdsResponse response = new ConversationIdsResponse();
        response.setConversationIds(conversationService.getConversationIds(session.getUserId()));
        return response;
    }

    public ConversationIdsHashResponse getConversationIdsHash(SessionPrincipal session) {
        ConversationIdsHashResponse response = new ConversationIdsHashResponse();
        response.setHash(conversationService.getConversationIdsHash(session.getUserId()));
        return response;
    }

    public ConversationIncrementalSyncResponse syncConversations(
            SessionPrincipal session,
            String versionId,
            Long version,
            Long idHash) {
        ConversationIncrementalSyncResult result = conversationService.syncConversations(
                session.getUserId(),
                versionId,
                version == null ? 0L : version,
                idHash == null ? 0L : idHash
        );
        List<UserConversation> inserts = safeConversations(result.getInsert());
        List<UserConversation> updates = safeConversations(result.getUpdate());
        ConversationDisplayEnricher.EnrichedSyncLists enriched =
                displayEnricher.enrichIncrementalSync(session.getUserId(), inserts, updates);

        ConversationIncrementalSyncResponse response = new ConversationIncrementalSyncResponse();
        response.setVersionId(result.getVersionId());
        response.setVersion(result.getVersion());
        response.setIdHash(result.getIdHash());
        response.setFull(result.isFull());
        response.setInsert(enriched.inserts());
        response.setUpdate(enriched.updates());
        response.setDelete(result.getDelete());
        response.setReadStateChangedConversationIds(result.getReadStateChangedConversationIds());
        return response;
    }

    public ConversationIdsResponse getNotNotifyConversationIds(SessionPrincipal session) {
        ConversationIdsResponse response = new ConversationIdsResponse();
        response.setConversationIds(conversationService.getNotNotifyConversationIds(session.getUserId()));
        return response;
    }

    public ConversationIdsResponse getPinnedConversationIds(SessionPrincipal session) {
        ConversationIdsResponse response = new ConversationIdsResponse();
        response.setConversationIds(conversationService.getPinnedConversationIds(session.getUserId()));
        return response;
    }

    public void setConversations(SessionPrincipal session, SetConversationsRequest request) {
        List<String> ownerUserIds = new ArrayList<>(1);
        ownerUserIds.add(session.getUserId());
        conversationService.setConversations(ownerUserIds, request.getPayload());
    }

    public void deleteConversation(SessionPrincipal session, String conversationId) {
        conversationService.deleteConversation(session.getUserId(), conversationId);
    }

    public List<ConversationMaxSeqResponse> getConversationMaxSeqs(SessionPrincipal session, List<String> conversationIds) {
        if (conversationIds != null && conversationIds.size() > MAX_EXPLICIT_CONVERSATION_IDS) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        List<String> requestedIds = conversationIds == null ? List.of() : conversationIds;
        return conversationSyncService.getConversationMaxSeqs(session.getUserId(), requestedIds).entrySet().stream()
                .map(entry -> {
                    ConversationMaxSeqResponse response = new ConversationMaxSeqResponse();
                    response.setConversationId(entry.getKey());
                    response.setMaxSeq(entry.getValue());
                    return response;
                })
                .toList();
    }

    public ConversationMaxSeqPageResponse getConversationMaxSeqsPage(
            SessionPrincipal session,
            List<String> conversationIds,
            String cursor,
            int limit) {
        if (conversationIds != null && conversationIds.size() > MAX_PAGED_EXPLICIT_CONVERSATION_IDS) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        int boundedLimit = limit <= 0 ? DEFAULT_SYNC_PAGE_LIMIT : Math.min(limit, MAX_SYNC_PAGE_LIMIT);
        ConversationMaxSeqPage page = conversationSyncService.getConversationMaxSeqsPage(
                session.getUserId(), conversationIds, cursor, boundedLimit);
        ConversationMaxSeqPageResponse response = new ConversationMaxSeqPageResponse();
        if (page != null) {
            if (page.getMaxSeqs() != null) {
                for (Map.Entry<String, Long> entry : page.getMaxSeqs().entrySet()) {
                    ConversationMaxSeqResponse item = new ConversationMaxSeqResponse();
                    item.setConversationId(entry.getKey());
                    item.setMaxSeq(entry.getValue());
                    response.getItems().add(item);
                }
            }
            response.setNextCursor(page.getNextCursor());
            response.setHasMore(page.isHasMore());
        }
        return response;
    }

    public PullMessagesResponse pullMessages(
            SessionPrincipal session,
            PullMessagesRequest request) {
        if (request.getRanges() != null && request.getRanges().size() > MAX_PULL_RANGES_PER_REQUEST) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        // 不在 facade 层静默截断超出 50 条的区间，完整透传交由同步服务返回 completed=false 的可续拉位点。
        List<SeqRangeRequest> ranges = request.getRanges() == null
                ? List.of()
                : request.getRanges().stream()
                .map(this::toSeqRangeRequest)
                .toList();
        int requestedLimit = request.getLimitPerConversation();
        int boundedLimit = requestedLimit <= 0 ? 100 : Math.min(requestedLimit, 200);
        PullMessages pulled =
                conversationSyncService.pullMessagesBySeqRanges(
                        session.getUserId(),
                        ranges,
                        boundedLimit
                );
        Map<String, String> senderNicknames = resolvePulledSenderNicknames(pulled);
        PullMessagesResponse response = new PullMessagesResponse();
        for (Map.Entry<String, List<Message>> entry : pulled.getMessagesByConversation().entrySet()) {
            String conversationId = entry.getKey();
            PulledConversationMessagesResponse item = new PulledConversationMessagesResponse();
            item.setConversationId(conversationId);
            item.setEndSeq(pulled.getEndSeqByConversation().getOrDefault(conversationId, 0L));
            item.setCompleted(Boolean.TRUE.equals(pulled.getCompletedByConversation().get(conversationId)));
            item.setMessages(entry.getValue().stream()
                    .map(message -> toSyncMessageResponse(message, senderNicknames))
                    .toList());
            response.getConversations().add(item);
        }
        return response;
    }

    public List<ConversationReadSnapshotResponse> getConversationReadSnapshots(
            SessionPrincipal session,
            List<String> conversationIds) {
        if (conversationIds != null && conversationIds.size() > MAX_EXPLICIT_CONVERSATION_IDS) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        List<String> requestedIds = conversationIds == null ? List.of() : conversationIds;
        return conversationSyncService.getConversationReadSnapshots(session.getUserId(), requestedIds)
                .values()
                .stream()
                .map(this::toConversationReadSnapshotResponse)
                .toList();
    }

    public ConversationReadSnapshotPageResponse getConversationReadSnapshotsPage(
            SessionPrincipal session,
            List<String> conversationIds,
            String cursor,
            int limit) {
        if (conversationIds != null && conversationIds.size() > MAX_PAGED_EXPLICIT_CONVERSATION_IDS) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        int boundedLimit = limit <= 0 ? DEFAULT_SYNC_PAGE_LIMIT : Math.min(limit, MAX_SYNC_PAGE_LIMIT);
        ConversationReadSnapshotPage page = conversationSyncService.getConversationReadSnapshotsPage(
                session.getUserId(), conversationIds, cursor, boundedLimit);
        ConversationReadSnapshotPageResponse response = new ConversationReadSnapshotPageResponse();
        if (page != null) {
            if (page.getSnapshots() != null) {
                for (ConversationReadSnapshot snapshot : page.getSnapshots().values()) {
                    response.getItems().add(toConversationReadSnapshotResponse(snapshot));
                }
            }
            response.setNextCursor(page.getNextCursor());
            response.setHasMore(page.isHasMore());
        }
        return response;
    }

    public void ackReadSeq(SessionPrincipal session, String conversationId, AckReadSeqRequest request) {
        readStateService.acknowledge(session.getUserId(), conversationId, request.getReadSeq());
    }

    public MessageMutationResponse revokeMessage(
            SessionPrincipal session,
            String conversationId,
            RevokeMessageRequest request) {
        MessageMutationResult result = messageMutationService.revoke(
                session.getUserId(), conversationId, request.getServerMsgId(), request.getReason());
        if (result == null || !result.isSuccess()) {
            throw new BusinessException(resolveMutationErrorCode(
                    result == null ? 0 : result.getErrorCode()));
        }
        return toMutationResponse(result);
    }

    public PendingSendStatusResponse checkPendingSendStatus(
            SessionPrincipal session,
            String conversationId,
            PendingSendStatusRequest request) {
        List<PendingSendStatusItem> statuses = messageHistoryQueryService.checkPendingSendStatus(
                session.getUserId(), conversationId, request.getClientMsgIds());
        PendingSendStatusResponse response = new PendingSendStatusResponse();
        response.setConversationId(conversationId);
        if (statuses != null) {
            for (PendingSendStatusItem item : statuses) {
                if (item == null) {
                    continue;
                }
                PendingSendStatusItemResponse itemResponse = new PendingSendStatusItemResponse();
                itemResponse.setClientMsgId(item.getClientMsgId());
                itemResponse.setStatus(item.getStatus());
                itemResponse.setServerMsgId(item.getServerMsgId());
                itemResponse.setSeq(item.getSeq());
                itemResponse.setErrorCode(item.getErrorCode());
                itemResponse.setRejectedAt(item.getRejectedAt());
                response.getItems().add(itemResponse);
            }
        }
        return response;
    }

    public List<HistoryMessageResponse> getConversationMessages(SessionPrincipal session, ListConversationMessagesRequest request) {
        int boundedLimit = request.getLimit() <= 0 ? 50 : Math.min(request.getLimit(), 200);
        return messageHistoryQueryService.getConversationMessages(session, request.getConversationId(), boundedLimit).stream()
                .map(message -> {
                    HistoryMessageResponse response = new HistoryMessageResponse();
                    response.setSequence(message.getSequence());
                    response.setServerMsgId(message.getServerMsgId());
                    response.setSenderId(message.getSenderId());
                    response.setSenderName(message.getSenderName());
                    response.setContent(message.getContent());
                    response.setPreviewType(message.getPreviewType());
                    response.setSendTime(message.getSendTime());
                    response.setRevoked(message.isRevoked());
                    response.setRevokeOperatorUserId(message.getRevokeOperatorUserId());
                    response.setRevokeOperatorName(message.getRevokeOperatorName());
                    response.setRevokedAt(message.getRevokedAt());
                    response.setMutationVersion(message.getMutationVersion());
                    return response;
                })
                .toList();
    }

    public MessageMutationSyncResponse syncMessageMutations(
            SessionPrincipal session,
            String conversationId,
            long afterCreatedAt,
            String afterMutationId,
            int limit) {
        int boundedLimit = limit <= 0 ? 100 : Math.min(limit, 200);
        MessageMutationSyncResult result = messageMutationService.sync(
                session.getUserId(), conversationId, afterCreatedAt, afterMutationId, boundedLimit);
        if (result == null || !result.isSuccess()) {
            throw new BusinessException(resolveMutationErrorCode(
                    result == null ? 0 : result.getErrorCode()));
        }
        MessageMutationSyncResponse response = new MessageMutationSyncResponse();
        response.setMutations(result.getMutations().stream().map(this::toMutationResponse).toList());
        response.setNextCreatedAt(result.getNextCreatedAt());
        response.setNextMutationId(result.getNextMutationId());
        response.setHasMore(result.isHasMore());
        return response;
    }

    private static ErrorCode resolveMutationErrorCode(int code) {
        if (code <= 0) {
            return ErrorCode.INTERNAL_ERROR;
        }
        return ErrorCode.findByCode(code)
                .filter(errorCode -> errorCode != ErrorCode.SUCCESS)
                .orElse(ErrorCode.INTERNAL_ERROR);
    }

    /**
     * 控制事件 Outbox 已移除，保留空页响应以兼容现有 HTTP 客户端与 SDK。
     */
    public ConversationControlEventSyncResponse syncControlEvents(
            SessionPrincipal session,
            long cursor,
            int limit) {
        ConversationControlEventSyncResponse response = new ConversationControlEventSyncResponse();
        response.setEvents(List.of());
        response.setNextCursor(Math.max(0L, cursor));
        response.setHasMore(false);
        return response;
    }

    private MessageMutationResponse toMutationResponse(MessageMutationResult mutation) {
        MessageMutationResponse response = new MessageMutationResponse();
        response.setMutationId(mutation.getMutationId());
        response.setConversationId(mutation.getConversationId());
        response.setServerMsgId(mutation.getServerMsgId());
        response.setOperatorUserId(mutation.getOperatorUserId());
        response.setOperatorName(mutation.getOperatorName());
        response.setTargetSenderId(mutation.getTargetSenderId());
        response.setTargetSenderName(mutation.getTargetSenderName());
        response.setRevokedAt(mutation.getRevokedAt());
        response.setMutationVersion(mutation.getMutationVersion());
        response.setReason(mutation.getReason());
        return response;
    }

    private List<ConversationResponse> toConversationResponses(String ownerUserId, List<UserConversation> conversations) {
        return displayEnricher.toConversationResponses(ownerUserId, conversations);
    }

    private List<UserConversation> safeConversations(List<UserConversation> conversations) {
        return conversations == null ? new ArrayList<>() : conversations;
    }

    private Map<String, String> resolvePulledSenderNicknames(PullMessages pulled) {
        return displayEnricher.resolvePulledSenderNicknames(pulled);
    }

    private SeqRangeRequest toSeqRangeRequest(SeqRangeItemRequest request) {
        SeqRangeRequest range = new SeqRangeRequest();
        range.setConversationId(request.getConversationId());
        range.setBeginSeq(request.getBeginSeq());
        range.setEndSeq(request.getEndSeq());
        return range;
    }

    private ConversationReadSnapshotResponse toConversationReadSnapshotResponse(ConversationReadSnapshot snapshot) {
        ConversationReadSnapshotResponse response = new ConversationReadSnapshotResponse();
        response.setConversationId(snapshot.getConversationId());
        response.setReadSeq(snapshot.getReadSeq());
        response.setMaxSeq(snapshot.getMaxSeq());
        response.setUnreadCount(snapshot.getUnreadCount());
        response.setUnreadPendingCalibration(snapshot.isUnreadPendingCalibration());
        response.setPeerDeliveredSeq(snapshot.getPeerDeliveredSeq());
        response.setPeerReadSeq(snapshot.getPeerReadSeq());
        return response;
    }

    private SyncMessageResponse toSyncMessageResponse(Message message, Map<String, String> senderNicknames) {
        SyncMessageResponse response = new SyncMessageResponse();
        response.setSeq(message.getSeq());
        response.setClientMsgId(message.getClientMsgId());
        response.setServerMsgId(message.getServerMsgId());
        response.setSenderId(message.getSenderId());
        String resolvedNickname = senderNicknames.get(message.getSenderId());
        response.setSenderNickName(resolvedNickname != null && !resolvedNickname.isBlank()
                ? resolvedNickname
                : message.getSenderNickName());
        response.setReceiverId(message.getReceiverId());
        response.setGroupId(message.getGroupId());
        response.setContentType(message.getContentType() == null ? null : message.getContentType().getCode());
        response.setSessionType(message.getChatType() == null ? null : message.getChatType().getCode());
        response.setContent(message.getContent());
        response.setSendTime(message.getSendTime());
        response.setCreateTime(message.getCreateTime());
        response.setStatus(message.getStatus() == null ? null : message.getStatus().getCode());
        response.setPlatformType(message.getPlatformType() == null ? null : message.getPlatformType().getCode());
        response.setUniqueId(message.getUniqueId());
        response.setSource(message.getSource() == null ? null : message.getSource().getCode());
        response.setAttributes(message.getAttributes());
        return response;
    }

    private static long sortTime(UserConversation conversation) {
        if (conversation == null) {
            return Long.MIN_VALUE;
        }
        return conversation.getUpdatedAt();
    }
}
