package com.cheeseocean.im.apiserver.facade;

import com.cheeseocean.im.apiserver.model.request.BatchGetConversationsRequest;
import com.cheeseocean.im.apiserver.model.request.PullMessagesRequest;
import com.cheeseocean.im.apiserver.model.request.RevokeMessageRequest;
import com.cheeseocean.im.apiserver.model.request.SeqRangeItemRequest;
import com.cheeseocean.im.apiserver.model.request.GetConversationRequest;
import com.cheeseocean.im.apiserver.model.request.ListConversationMessagesRequest;
import com.cheeseocean.im.apiserver.model.request.ListConversationsRequest;
import com.cheeseocean.im.apiserver.model.request.SetConversationsRequest;
import com.cheeseocean.im.apiserver.model.request.AckReadSeqRequest;
import com.cheeseocean.im.apiserver.model.response.ConversationIdsHashResponse;
import com.cheeseocean.im.apiserver.model.response.ConversationIdsResponse;
import com.cheeseocean.im.apiserver.model.response.ConversationIncrementalSyncResponse;
import com.cheeseocean.im.apiserver.model.response.ConversationControlEventResponse;
import com.cheeseocean.im.apiserver.model.response.ConversationControlEventSyncResponse;
import com.cheeseocean.im.apiserver.model.response.ConversationMaxSeqResponse;
import com.cheeseocean.im.apiserver.model.response.ConversationReadSnapshotResponse;
import com.cheeseocean.im.apiserver.model.response.ConversationResponse;
import com.cheeseocean.im.apiserver.model.response.HistoryMessageResponse;
import com.cheeseocean.im.apiserver.model.response.MessageMutationResponse;
import com.cheeseocean.im.apiserver.model.response.MessageMutationSyncResponse;
import com.cheeseocean.im.apiserver.model.response.PullMessagesResponse;
import com.cheeseocean.im.apiserver.model.response.PulledConversationMessagesResponse;
import com.cheeseocean.im.apiserver.model.response.SyncMessageResponse;
import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.User;
import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.ConversationSyncService;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.dto.conversation.ConversationIncrementalSyncResult;
import com.cheeseocean.im.common.api.dto.conversation.ConversationReadSnapshot;
import com.cheeseocean.im.common.api.dto.conversation.PullMessages;
import com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest;
import com.cheeseocean.im.common.api.conversation.ConversationControlEventQueryService;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageMutationResult;
import com.cheeseocean.im.common.api.dto.message.MessageMutationSyncResult;
import com.cheeseocean.im.common.api.enums.ConversationKind;
import com.cheeseocean.im.common.api.group.GroupMembershipQueryService;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.api.message.MessageMutationService;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.api.user.UserInfoService;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 会话 HTTP facade，负责处理登录态解析和 HTTP 查询编排。
 *
 * @author xxxcrel
 */
@Service
public class ConversationFacade {

    private final ConversationService conversationService;
    private final ConversationSyncService conversationSyncService;
    private final ReadStateService readStateService;
    private final ConversationControlEventQueryService controlEventQueryService;
    private final MessageHistoryQueryService messageHistoryQueryService;
    private final UserInfoService userInfoService;
    private final GroupMembershipQueryService groupMembershipQueryService;
    private final MessageMutationService messageMutationService;

    /** 所有远程依赖由 consumer 配置提供，纯构造器也可直接注入测试替身。 */
    public ConversationFacade(
            ConversationService conversationService,
            ConversationSyncService conversationSyncService,
            ReadStateService readStateService,
            MessageHistoryQueryService messageHistoryQueryService,
            ConversationControlEventQueryService controlEventQueryService,
            UserInfoService userInfoService,
            GroupMembershipQueryService groupMembershipQueryService,
            MessageMutationService messageMutationService) {
        this.conversationService = conversationService;
        this.conversationSyncService = conversationSyncService;
        this.readStateService = readStateService;
        this.messageHistoryQueryService = messageHistoryQueryService;
        this.controlEventQueryService = controlEventQueryService;
        this.userInfoService = userInfoService;
        this.groupMembershipQueryService = groupMembershipQueryService;
        this.messageMutationService = messageMutationService;
    }

    public List<ConversationResponse> listConversations(SessionPrincipal session, ListConversationsRequest request) {
        int effectiveLimit = Math.max(1, request.getLimit());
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
        if (conversation == null) {
            return null;
        }
        List<UserConversation> single = List.of(conversation);
        Map<String, String> nicknames = resolveDirectNicknames(single);
        Map<String, String> groupNames = resolveGroupNames(session.getUserId(), single);
        return toConversationResponse(conversation, nicknames, groupNames);
    }

    public List<ConversationResponse> getConversations(SessionPrincipal session, BatchGetConversationsRequest request) {
        return toConversationResponses(
                session.getUserId(),
                safeConversations(conversationService.getConversations(session.getUserId(), request.getConversationIds())));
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
        List<UserConversation> combined = new ArrayList<>(inserts.size() + updates.size());
        combined.addAll(inserts);
        combined.addAll(updates);
        Map<String, String> nicknames = resolveDirectNicknames(combined);
        Map<String, String> groupNames = resolveGroupNames(session.getUserId(), combined);

        ConversationIncrementalSyncResponse response = new ConversationIncrementalSyncResponse();
        response.setVersionId(result.getVersionId());
        response.setVersion(result.getVersion());
        response.setIdHash(result.getIdHash());
        response.setFull(result.isFull());
        response.setInsert(inserts.stream()
                .map(c -> toConversationResponse(c, nicknames, groupNames))
                .filter(Objects::nonNull)
                .toList());
        response.setUpdate(updates.stream()
                .map(c -> toConversationResponse(c, nicknames, groupNames))
                .filter(Objects::nonNull)
                .toList());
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
        List<String> boundedIds = conversationIds == null ? List.of() : conversationIds.stream().limit(200).toList();
        return conversationSyncService.getConversationMaxSeqs(session.getUserId(), boundedIds).entrySet().stream()
                .map(entry -> {
                    ConversationMaxSeqResponse response = new ConversationMaxSeqResponse();
                    response.setConversationId(entry.getKey());
                    response.setMaxSeq(entry.getValue());
                    return response;
                })
                .toList();
    }

    public PullMessagesResponse pullMessages(
            SessionPrincipal session,
            PullMessagesRequest request) {
        List<SeqRangeRequest> ranges = request.getRanges() == null
                ? List.of()
                : request.getRanges().stream()
                .limit(50)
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
        List<String> boundedIds = conversationIds == null ? List.of() : conversationIds.stream().limit(200).toList();
        return conversationSyncService.getConversationReadSnapshots(session.getUserId(), boundedIds)
                .values()
                .stream()
                .map(this::toConversationReadSnapshotResponse)
                .toList();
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
            throw new IllegalStateException(result == null ? "撤回失败" : result.getErrorMessage());
        }
        return toMutationResponse(result);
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
            throw new IllegalStateException(result == null ? "mutation 同步失败" : result.getErrorMessage());
        }
        MessageMutationSyncResponse response = new MessageMutationSyncResponse();
        response.setMutations(result.getMutations().stream().map(this::toMutationResponse).toList());
        response.setNextCreatedAt(result.getNextCreatedAt());
        response.setNextMutationId(result.getNextMutationId());
        response.setHasMore(result.isHasMore());
        return response;
    }

    public ConversationControlEventSyncResponse syncControlEvents(
            SessionPrincipal session,
            long cursor,
            int limit) {
        if (controlEventQueryService == null) {
            throw new IllegalStateException("控制事件同步暂不可用");
        }
        int pageSize = Math.max(1, Math.min(limit, 200));
        List<ConversationControlEvent> events = controlEventQueryService.findAfter(
                session.getUserId(), Math.max(0L, cursor), pageSize);
        ConversationControlEventSyncResponse response = new ConversationControlEventSyncResponse();
        response.setEvents(events.stream().map(this::toControlEventResponse).toList());
        response.setNextCursor(events.isEmpty() ? Math.max(0L, cursor) : events.get(events.size() - 1).getCursor());
        response.setHasMore(events.size() == pageSize);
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

    private ConversationControlEventResponse toControlEventResponse(ConversationControlEvent event) {
        ConversationControlEventResponse response = new ConversationControlEventResponse();
        response.setEventId(event.getEventId());
        response.setCursor(event.getCursor());
        response.setConversationId(event.getConversationId());
        response.setType(event.getType().getCode());
        response.setPayload(event.getPayload());
        response.setCreatedAt(event.getCreatedAt());
        response.setExpiresAt(event.getExpiresAt());
        return response;
    }

    private List<ConversationResponse> toConversationResponses(String ownerUserId, List<UserConversation> conversations) {
        if (conversations == null || conversations.isEmpty()) {
            return List.of();
        }
        Map<String, String> nicknames = resolveDirectNicknames(conversations);
        Map<String, String> groupNames = resolveGroupNames(ownerUserId, conversations);
        return conversations.stream()
                .map(conversation -> toConversationResponse(conversation, nicknames, groupNames))
                .filter(Objects::nonNull)
                .toList();
    }

    private ConversationResponse toConversationResponse(
            UserConversation conversation,
            Map<String, String> nicknamesByUserId,
            Map<String, String> groupNamesByGroupId) {
        if (conversation == null) {
            return null;
        }
        ConversationKind kind = resolveKind(conversation);
        ConversationResponse response = new ConversationResponse();
        response.setOwnerUserId(conversation.getOwnerUserId());
        response.setConversationId(conversation.getConversationId());
        response.setConversationType(conversation.getChatType());
        response.setTargetId(kind == ConversationKind.DIRECT
                ? resolveDirectTargetUserId(conversation)
                : resolveGroupTargetId(conversation));
        response.setReceiveOpt(conversation.getReceiveOpt());
        response.setUnreadCount(conversation.getUnreadCount());
        response.setPinned(conversation.isPinned());
        response.setAttachedInfo(conversation.getAttachedInfo());
        response.setGroupAtType(conversation.getGroupAtType());
        response.setAutoCleanup(conversation.isAutoCleanup());
        response.setCleanupCycle(conversation.getCleanupCycle());
        response.setLatestCleanupTime(conversation.getLatestCleanupTime());
        response.setCreatedAt(conversation.getCreatedAt());
        response.setUpdatedAt(conversation.getUpdatedAt());
        response.setKind(kind);
        response.setTitle(resolveTitle(conversation, kind, nicknamesByUserId, groupNamesByGroupId));
        response.setSubtitle(resolveSubtitle(kind));
        response.setNotification(kind == ConversationKind.NOTIFICATION);
        return response;
    }

    private List<UserConversation> safeConversations(List<UserConversation> conversations) {
        return conversations == null ? new ArrayList<>() : conversations;
    }

    private ConversationKind resolveKind(UserConversation conversation) {
        return switch (conversation.getChatType()) {
            case 2 -> ConversationKind.GROUP;
            case 3 -> ConversationKind.NOTIFICATION;
            default -> ConversationKind.DIRECT;
        };
    }

    private String resolveTitle(
            UserConversation conversation,
            ConversationKind kind,
            Map<String, String> nicknamesByUserId,
            Map<String, String> groupNamesByGroupId) {
        return switch (kind) {
            case GROUP, CHANNEL -> {
                String groupId = resolveGroupTargetId(conversation);
                String groupName = groupNamesByGroupId.get(groupId);
                yield (groupName != null && !groupName.isBlank())
                        ? groupName
                        : defaultValue(groupId, conversation.getConversationId());
            }
            case NOTIFICATION -> "System notifications";
            case DIRECT -> {
                String userId = resolveDirectTargetUserId(conversation);
                String nickname = nicknamesByUserId.get(userId);
                yield (nickname != null && !nickname.isBlank()) ? nickname : userId;
            }
        };
    }

    private String resolveGroupTargetId(UserConversation conversation) {
        if (conversation == null) {
            return "";
        }
        String targetId = conversation.getTargetId();
        if (targetId != null && !targetId.isBlank() && !targetId.startsWith("g:")) {
            return targetId;
        }
        String convId = conversation.getConversationId();
        if (convId != null && convId.startsWith("g:")) {
            return convId.substring("g:".length());
        }
        return defaultValue(targetId, convId);
    }

    private String resolveDirectTargetUserId(UserConversation conversation) {
        if (conversation == null) {
            return "";
        }
        String targetId = conversation.getTargetId();
        if (targetId != null && !targetId.isBlank() && !targetId.startsWith("s:")) {
            return targetId;
        }
        String convId = conversation.getConversationId();
        if (convId != null && convId.startsWith("s:")) {
            String[] parts = convId.split(":");
            if (parts.length == 3) {
                String owner = conversation.getOwnerUserId();
                if (owner != null && owner.equals(parts[1])) {
                    return parts[2];
                }
                if (owner != null && owner.equals(parts[2])) {
                    return parts[1];
                }
                return parts[2];
            }
        }
        return defaultValue(targetId, convId);
    }

    private String resolveSubtitle(ConversationKind kind) {
        return switch (kind) {
            case GROUP -> "Group conversation";
            case NOTIFICATION -> "Notification conversation";
            case CHANNEL -> "Channel conversation";
            case DIRECT -> "Direct conversation";
        };
    }

    private Map<String, String> resolveDirectNicknames(List<UserConversation> conversations) {
        if (userInfoService == null || conversations == null || conversations.isEmpty()) {
            return Map.of();
        }
        Set<String> targetUserIds = new LinkedHashSet<>();
        for (UserConversation conversation : conversations) {
            if (conversation == null || resolveKind(conversation) != ConversationKind.DIRECT) {
                continue;
            }
            String userId = resolveDirectTargetUserId(conversation);
            if (!userId.isBlank()) {
                targetUserIds.add(userId);
            }
        }
        if (targetUserIds.isEmpty()) {
            return Map.of();
        }
        return resolveNicknamesByUserIds(targetUserIds);
    }

    private Map<String, String> resolveGroupNames(String ownerUserId, List<UserConversation> conversations) {
        if (groupMembershipQueryService == null || ownerUserId == null || ownerUserId.isBlank()
                || conversations == null || conversations.isEmpty()) {
            return Map.of();
        }
        Set<String> groupIds = new LinkedHashSet<>();
        for (UserConversation conversation : conversations) {
            if (conversation == null) {
                continue;
            }
            ConversationKind kind = resolveKind(conversation);
            if (kind != ConversationKind.GROUP && kind != ConversationKind.CHANNEL) {
                continue;
            }
            String groupId = resolveGroupTargetId(conversation);
            if (!groupId.isBlank()) {
                groupIds.add(groupId);
            }
        }
        if (groupIds.isEmpty()) {
            return Map.of();
        }
        try {
            List<Group> groups = groupMembershipQueryService.queryMemberGroups(ownerUserId, new ArrayList<>(groupIds));
            if (groups == null || groups.isEmpty()) {
                return Map.of();
            }
            Map<String, String> names = new HashMap<>(groups.size());
            for (Group group : groups) {
                if (group != null && group.getGroupId() != null
                        && group.getGroupName() != null && !group.getGroupName().isBlank()) {
                    names.put(group.getGroupId(), group.getGroupName());
                }
            }
            return names;
        } catch (Exception ignored) {
            // 群资料查询异常时降级展示 groupId，避免会话列表整体失败。
            return Map.of();
        }
    }

    private Map<String, String> resolvePulledSenderNicknames(PullMessages pulled) {
        if (pulled == null || pulled.getMessagesByConversation() == null || pulled.getMessagesByConversation().isEmpty()) {
            return Map.of();
        }
        Set<String> senderIds = new LinkedHashSet<>();
        for (List<Message> messages : pulled.getMessagesByConversation().values()) {
            if (messages == null) {
                continue;
            }
            for (Message message : messages) {
                if (message != null && message.getSenderId() != null && !message.getSenderId().isBlank()) {
                    senderIds.add(message.getSenderId());
                }
            }
        }
        return resolveNicknamesByUserIds(senderIds);
    }

    private Map<String, String> resolveNicknamesByUserIds(Set<String> userIds) {
        if (userInfoService == null || userIds == null || userIds.isEmpty()) {
            return Map.of();
        }
        try {
            List<User> users = userInfoService.getUsersInfo(new ArrayList<>(userIds));
            if (users == null || users.isEmpty()) {
                return Map.of();
            }
            Map<String, String> nicknames = new HashMap<>(users.size());
            for (User user : users) {
                if (user != null && user.getUserId() != null
                        && user.getNickname() != null && !user.getNickname().isBlank()) {
                    nicknames.put(user.getUserId(), user.getNickname());
                }
            }
            return nicknames;
        } catch (Exception ignored) {
            // 用户资料服务异常时降级展示原 ID，避免主链路失败。
            return Map.of();
        }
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

    private String defaultValue(String preferred, String fallback) {
        if (preferred != null && !preferred.isBlank()) {
            return preferred;
        }
        return fallback == null ? "" : fallback;
    }

    private static long sortTime(UserConversation conversation) {
        if (conversation == null) {
            return Long.MIN_VALUE;
        }
        return conversation.getUpdatedAt();
    }
}
