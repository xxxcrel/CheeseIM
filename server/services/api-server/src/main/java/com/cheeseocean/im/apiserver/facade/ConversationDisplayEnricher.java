package com.cheeseocean.im.apiserver.facade;

import com.cheeseocean.im.apiserver.model.response.ConversationResponse;
import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.User;
import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.dto.conversation.PullMessages;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.ConversationKind;
import com.cheeseocean.im.common.api.group.GroupMembershipQueryService;
import com.cheeseocean.im.common.api.user.UserInfoService;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 会话与同步消息的展示字段回填器（批量解析对端昵称、群名、发件人昵称并映射 {@link ConversationResponse}）。
 *
 * <p>隔离展示层组装与资料降级逻辑，使 {@link ConversationFacade} 专注参数边界与 RPC 编排。</p>
 */
final class ConversationDisplayEnricher {

    private final UserInfoService userInfoService;
    private final GroupMembershipQueryService groupMembershipQueryService;

    ConversationDisplayEnricher(
            UserInfoService userInfoService,
            GroupMembershipQueryService groupMembershipQueryService) {
        this.userInfoService = userInfoService;
        this.groupMembershipQueryService = groupMembershipQueryService;
    }

    record EnrichedSyncLists(List<ConversationResponse> inserts, List<ConversationResponse> updates) {
    }

    List<ConversationResponse> toConversationResponses(String ownerUserId, List<UserConversation> conversations) {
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

    ConversationResponse toConversationResponse(String ownerUserId, UserConversation conversation) {
        if (conversation == null) {
            return null;
        }
        List<UserConversation> single = List.of(conversation);
        Map<String, String> nicknames = resolveDirectNicknames(single);
        Map<String, String> groupNames = resolveGroupNames(ownerUserId, single);
        return toConversationResponse(conversation, nicknames, groupNames);
    }

    EnrichedSyncLists enrichIncrementalSync(
            String ownerUserId,
            List<UserConversation> inserts,
            List<UserConversation> updates) {
        List<UserConversation> combined = new ArrayList<>(inserts.size() + updates.size());
        combined.addAll(inserts);
        combined.addAll(updates);
        Map<String, String> nicknames = resolveDirectNicknames(combined);
        Map<String, String> groupNames = resolveGroupNames(ownerUserId, combined);
        return new EnrichedSyncLists(
                inserts.stream()
                        .map(c -> toConversationResponse(c, nicknames, groupNames))
                        .filter(Objects::nonNull)
                        .toList(),
                updates.stream()
                        .map(c -> toConversationResponse(c, nicknames, groupNames))
                        .filter(Objects::nonNull)
                        .toList());
    }

    Map<String, String> resolvePulledSenderNicknames(PullMessages pulled) {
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
        return targetUserIds.isEmpty() ? Map.of() : resolveNicknamesByUserIds(targetUserIds);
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
            List<String> groupIdList = new ArrayList<>(groupIds);
            Map<String, String> names = new HashMap<>(groupIdList.size());
            for (int offset = 0; offset < groupIdList.size(); offset += 200) {
                List<String> chunk = groupIdList.subList(offset, Math.min(offset + 200, groupIdList.size()));
                List<Group> groups = groupMembershipQueryService.queryMemberGroups(ownerUserId, new ArrayList<>(chunk));
                if (groups == null || groups.isEmpty()) {
                    continue;
                }
                for (Group group : groups) {
                    if (group != null && group.getGroupId() != null
                            && group.getGroupName() != null && !group.getGroupName().isBlank()) {
                        names.put(group.getGroupId(), group.getGroupName());
                    }
                }
            }
            return names;
        } catch (Exception ignored) {
            // 群资料查询异常时降级展示 groupId，避免会话列表整体失败。
            return Map.of();
        }
    }

    private Map<String, String> resolveNicknamesByUserIds(Set<String> userIds) {
        if (userInfoService == null || userIds == null || userIds.isEmpty()) {
            return Map.of();
        }
        try {
            List<String> userIdList = new ArrayList<>(userIds);
            Map<String, String> nicknames = new HashMap<>(userIdList.size());
            for (int offset = 0; offset < userIdList.size(); offset += 200) {
                List<String> chunk = userIdList.subList(offset, Math.min(offset + 200, userIdList.size()));
                List<User> users = userInfoService.getUsersInfo(new ArrayList<>(chunk));
                if (users == null || users.isEmpty()) {
                    continue;
                }
                for (User user : users) {
                    if (user != null && user.getUserId() != null
                            && user.getNickname() != null && !user.getNickname().isBlank()) {
                        nicknames.put(user.getUserId(), user.getNickname());
                    }
                }
            }
            return nicknames;
        } catch (Exception ignored) {
            // 用户资料服务异常时降级展示原 ID，避免主链路失败。
            return Map.of();
        }
    }

    private String defaultValue(String preferred, String fallback) {
        if (preferred != null && !preferred.isBlank()) {
            return preferred;
        }
        return fallback == null ? "" : fallback;
    }
}
