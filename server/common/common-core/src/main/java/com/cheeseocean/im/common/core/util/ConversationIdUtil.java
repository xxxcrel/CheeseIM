package com.cheeseocean.im.common.core.util;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.ChatType;

public final class ConversationIdUtil {

    private ConversationIdUtil() {
    }

    public static String buildConversationId(Message message) {
        return buildConversationId(message.getChatType(), message.getSenderId(), message.getReceiverId(), message.getGroupId());
    }

    public static String buildConversationId(ChatType chatType, String senderId, String receiverId, String groupId) {
        if (chatType == null) {
            throw new IllegalArgumentException("chatType required");
        }
        return switch (chatType) {
            case PRIVATE -> single(senderId, receiverId);
            case GROUP -> group(groupId);
            case NOTIFICATION -> notification(receiverId);
        };
    }

    /**
     * 计算 INGRESS 队列的分区 key
     * <p>
     * 重要：single chat 和 notification 消息使用相同的 key，会被归入同一批次，
     * 由消费方的 handleMsg / handleNotification 在批次内分别处理。
     *   SINGLE / NOTIFICATION → sort(senderId, recvId) 拼接，无前缀
     *   GROUP                 → groupId，无前缀
     */
    public static String buildQueueKey(ChatType chatType, String senderId, String receiverId, String groupId) {
        return switch (chatType) {
            case GROUP -> groupId;
            case PRIVATE, NOTIFICATION -> senderId.compareTo(receiverId) < 0
                    ? senderId + ":" + receiverId
                    : receiverId + ":" + senderId;
        };
    }

    public static String buildNotificationConversationId(Message message) {
        return buildNotificationConversationId(message.getChatType(), message.getReceiverId(), message.getGroupId());
    }

    /**
     * 计算通知会话 conversationId。
     * 与 buildConversationId 使用各自独立的 seq 计数器：
     *   SINGLE / NOTIFICATION → c3:{recvId}（接收方的通知收件箱）
     *   GROUP                 → c3:{groupId}（群通知频道）
     */
    public static String buildNotificationConversationId(ChatType chatType, String receiverId, String groupId) {
        return switch (chatType) {
            case PRIVATE, NOTIFICATION -> notification(receiverId);
            case GROUP -> "ng:" + groupId;
        };
    }

    public static String single(String userA, String userB) {
        if (userA == null || userB == null) {
            throw new IllegalArgumentException("single conversation users required");
        }
        return userA.compareTo(userB) < 0
                ? "s:" + userA + ":" + userB
                : "s:" + userB + ":" + userA;
    }

    public static String group(String groupId) {
        return "g:" + groupId;
    }

    public static String notification(String userId) {
        return "n:" + userId;
    }

    public static String peerUser(String conversationId, String currentUserId) {
        if (conversationId == null || currentUserId == null || !conversationId.startsWith("s:")) {
            return null;
        }
        String[] parts = conversationId.split(":");
        if (parts.length != 3) {
            return null;
        }
        if (currentUserId.equals(parts[1])) {
            return parts[2];
        }
        if (currentUserId.equals(parts[2])) {
            return parts[1];
        }
        return null;
    }

    /**
     * 按规范前缀（s:/g:/n:/ng:）解析消息归属会话 ID；若消息已显式携带规范 conversationId 则原样保留。
     */
    public static String resolveCanonicalConversationId(Message message, String fallbackReceiverId) {
        if (message == null) {
            return null;
        }
        if (isCanonical(message.getConversationId())) {
            return message.getConversationId();
        }
        ChatType chatType = message.getChatType();
        if (chatType == null) {
            return null;
        }
        boolean notification = chatType == ChatType.NOTIFICATION
                || (message.getOptions() != null && Boolean.TRUE.equals(message.getOptions().getNotification()));
        String receiverId = firstNonBlank(message.getReceiverId(), fallbackReceiverId);
        String groupId = message.getGroupId();
        if (notification) {
            if (chatType == ChatType.GROUP) {
                return isBlank(groupId) ? null : "ng:" + groupId;
            }
            return isBlank(receiverId) ? null : notification(receiverId);
        }
        return switch (chatType) {
            case PRIVATE -> (isBlank(message.getSenderId()) || isBlank(receiverId))
                    ? null
                    : single(message.getSenderId(), receiverId);
            case GROUP -> isBlank(groupId) ? null : group(groupId);
            case NOTIFICATION -> isBlank(receiverId) ? null : notification(receiverId);
        };
    }

    /**
     * 判断会话 ID 是否符合 s:/g:/n:/ng: 规范前缀。
     */
    public static boolean isCanonical(String conversationId) {
        if (isBlank(conversationId)) {
            return false;
        }
        if (conversationId.startsWith("s:")) {
            String[] parts = conversationId.split(":", -1);
            return parts.length == 3 && !isBlank(parts[1]) && !isBlank(parts[2]);
        }
        if (conversationId.startsWith("g:")) {
            return conversationId.length() > 2 && !isBlank(conversationId.substring(2));
        }
        if (conversationId.startsWith("ng:")) {
            return conversationId.length() > 3 && !isBlank(conversationId.substring(3));
        }
        if (conversationId.startsWith("n:")) {
            return conversationId.length() > 2 && !isBlank(conversationId.substring(2));
        }
        return false;
    }

    /**
     * 从群聊或群通知规范会话 ID（g:/ng:）提取真实 groupId；非群会话返回 null。
     */
    public static String extractGroupId(String conversationId) {
        if (isBlank(conversationId)) {
            return null;
        }
        if (conversationId.startsWith("ng:")) {
            String groupId = conversationId.substring(3);
            return isBlank(groupId) ? null : groupId;
        }
        if (conversationId.startsWith("g:")) {
            String groupId = conversationId.substring(2);
            return isBlank(groupId) ? null : groupId;
        }
        return null;
    }

    /**
     * 判断规范会话 ID 是否属于通知通道（n: 或 ng:）。
     */
    public static boolean isNotificationConversation(String conversationId) {
        return conversationId != null && (conversationId.startsWith("n:") || conversationId.startsWith("ng:"));
    }

    /**
     * 从规范会话 ID 推断会话类型，无法识别时返回 null。
     */
    public static ChatType inferChatType(String conversationId) {
        if (isBlank(conversationId)) {
            return null;
        }
        if (conversationId.startsWith("s:")) {
            return ChatType.PRIVATE;
        }
        if (conversationId.startsWith("g:") || conversationId.startsWith("ng:")) {
            return ChatType.GROUP;
        }
        if (conversationId.startsWith("n:")) {
            return ChatType.NOTIFICATION;
        }
        return null;
    }

    private static String firstNonBlank(String primary, String fallback) {
        return !isBlank(primary) ? primary : (!isBlank(fallback) ? fallback : null);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
