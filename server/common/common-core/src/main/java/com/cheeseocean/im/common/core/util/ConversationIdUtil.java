package com.cheeseocean.im.common.core.util;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.ChatType;

/**
 * 规范会话 ID（s:/g:/n:/ng:）构造、解析与校验工具。
 *
 * @author xxxcrel
 */
public final class ConversationIdUtil {

    private ConversationIdUtil() {
    }

    public static String buildConversationId(Message message) {
        return buildConversationId(message.getChatType(), message.getSenderId(), message.getReceiverId(), message.getGroupId());
    }

    /**
     * 严格基于消息业务路由字段派生规范会话 ID（s:/g:/n:/ng:），不采信入参预置的 {@code conversationId}。
     */
    public static String buildCanonicalConversationId(Message message) {
        if (message == null || message.getChatType() == null) {
            throw new IllegalArgumentException("chatType required");
        }
        ChatType chatType = message.getChatType();
        String canonical = deriveCanonicalConversationId(
                chatType,
                isNotificationMessage(message, chatType),
                message.getSenderId(),
                message.getReceiverId(),
                message.getGroupId());
        if (canonical == null) {
            throw new IllegalArgumentException("missing required routing id for chatType=" + chatType);
        }
        return canonical;
    }

    /**
     * 计算 INGRESS 队列规范持久身份分区键（s:/g:/n:/ng:）。
     *
     * <p>瞬态消息（{@code needHistory == false}）在可构造规范会话时仍复用同一规范键，
     * 仅在缺少持久路由字段时回退到 {@link #buildQueueKey}。</p>
     */
    public static String buildIngressPartitionKey(Message message) {
        if (message == null) {
            throw new IllegalArgumentException("message required");
        }
        boolean transientMessage = message.getOptions() != null
                && Boolean.FALSE.equals(message.getOptions().getNeedHistory());
        if (!transientMessage) {
            return buildCanonicalConversationId(message);
        }
        try {
            return buildCanonicalConversationId(message);
        } catch (IllegalArgumentException ignored) {
            return buildQueueKey(
                    message.getChatType(),
                    message.getSenderId(),
                    message.getReceiverId(),
                    message.getGroupId());
        }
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
     * 计算 INGRESS 队列的分区 key。
     *
     * <p>单聊与通知共享同一分区 key，进入同一消费批次后由 postmaster 按规范会话身份分流：
     * {@code PRIVATE / NOTIFICATION} → {@code min(senderId, receiverId):max(senderId, receiverId)}；
     * {@code GROUP} → {@code groupId}。</p>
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
     * 计算通知会话 conversationId，与普通会话使用各自独立的 seq 计数器：
     * {@code PRIVATE / NOTIFICATION} → {@code n:{receiverId}}，
     * {@code GROUP} → {@code ng:{groupId}}。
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
        return deriveCanonicalConversationId(
                chatType,
                isNotificationMessage(message, chatType),
                message.getSenderId(),
                firstNonBlank(message.getReceiverId(), fallbackReceiverId),
                message.getGroupId());
    }

    private static boolean isNotificationMessage(Message message, ChatType chatType) {
        return chatType == ChatType.NOTIFICATION
                || (message.getOptions() != null && Boolean.TRUE.equals(message.getOptions().getNotification()));
    }

    private static String deriveCanonicalConversationId(
            ChatType chatType,
            boolean notification,
            String senderId,
            String receiverId,
            String groupId) {
        if (notification) {
            if (chatType == ChatType.GROUP) {
                return isBlank(groupId) ? null : "ng:" + groupId;
            }
            return isBlank(receiverId) ? null : notification(receiverId);
        }
        return switch (chatType) {
            case PRIVATE -> (isBlank(senderId) || isBlank(receiverId))
                    ? null
                    : single(senderId, receiverId);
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
