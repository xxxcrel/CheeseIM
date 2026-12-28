package com.cheeseocean.im.common.api.protocol;

import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchPayload;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.GroupSendPermissionCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 群消息入站后权限拒绝通知的共享协议构造器。
 *
 * <p>统一维护控制事件幂等键、权限到 {@link ErrorCode} 的稳定映射、UTF-8 JSON 载荷结构
 * 以及在线 {@code CHAT_RECV}（{@link ContentType#MESSAGE_SEND_REJECTED}）下行信封，
 * 供 postmaster 即时推送与 postman 补偿调度器复用，避免两处协议漂移。</p>
 *
 * @author xxxcrel
 */
public final class MessageSendRejectedProtocol {

    /** 拒绝控制事件逻辑主键前缀。 */
    public static final String EVENT_ID_PREFIX = "send-rejected:";

    private static final ObjectMapper FALLBACK_OBJECT_MAPPER = new ObjectMapper();

    private MessageSendRejectedProtocol() {
    }

    /**
     * 基于被拒绝消息的 {@code serverMsgId} 生成确定性控制事件逻辑 ID。
     */
    public static String eventId(String rejectedServerMsgId) {
        if (isBlank(rejectedServerMsgId)) {
            throw new IllegalArgumentException("rejectedServerMsgId must not be blank");
        }
        return EVENT_ID_PREFIX + rejectedServerMsgId;
    }

    /**
     * 将群发送权限判定结果映射为客户端稳定错误码。
     */
    public static ErrorCode mapErrorCode(GroupSendPermissionCode permission) {
        if (permission == null) {
            return ErrorCode.GROUP_PERMISSION_DENIED;
        }
        return switch (permission) {
            case GROUP_NOT_FOUND -> ErrorCode.GROUP_NOT_FOUND;
            case GROUP_DISBANDED, GROUP_BANNED -> ErrorCode.GROUP_UNAVAILABLE;
            case NOT_MEMBER -> ErrorCode.GROUP_NOT_MEMBER;
            case MEMBER_MUTED -> ErrorCode.GROUP_MEMBER_MUTED;
            case INVALID_REQUEST -> ErrorCode.INVALID_PARAM;
            default -> ErrorCode.GROUP_PERMISSION_DENIED;
        };
    }

    /**
     * 构造拒绝事件的标准载荷映射，键顺序与跨端冻结契约保持一致。
     */
    public static Map<String, Object> buildPayloadMap(
            String conversationId,
            String serverMsgId,
            String clientMsgId,
            String senderId,
            GroupSendPermissionCode permission,
            String reason,
            long rejectedAt) {
        ErrorCode errorCode = mapErrorCode(permission);
        String permissionName = permission == null ? "MISSING" : permission.name();
        String effectiveReason = resolveReason(permission, errorCode, reason);

        Map<String, Object> payload = new LinkedHashMap<>(8);
        payload.put("conversationId", nonNull(conversationId));
        payload.put("serverMsgId", nonNull(serverMsgId));
        payload.put("clientMsgId", nonNull(clientMsgId));
        payload.put("senderId", nonNull(senderId));
        payload.put("code", errorCode.getCode());
        payload.put("permission", permissionName);
        payload.put("reason", effectiveReason);
        payload.put("rejectedAt", rejectedAt);
        return payload;
    }

    /**
     * 构造在线即时下发的 {@code CHAT_RECV} 控制通知信封。
     */
    public static ServerEnvelope toEnvelope(
            String eventId,
            String conversationId,
            String origClientMsgId,
            String origSenderId,
            ChatType origChatType,
            String origGroupId,
            long rejectedAt,
            String payloadJson) {
        String effectiveGroupId = isBlank(origGroupId) ? extractGroupId(conversationId) : origGroupId;
        String safePayload = isBlank(payloadJson) ? "{}" : payloadJson;

        Message notification = new Message();
        notification.setServerMsgId(eventId);
        notification.setClientMsgId(nonNull(origClientMsgId));
        notification.setSenderId(origSenderId);
        notification.setChatType(origChatType == null ? ChatType.GROUP : origChatType);
        if (!isBlank(effectiveGroupId)) {
            notification.setGroupId(effectiveGroupId);
        }
        if (!isBlank(conversationId)) {
            notification.setConversationId(conversationId);
        }
        notification.setContentType(ContentType.MESSAGE_SEND_REJECTED);
        notification.setContent(safePayload.getBytes(StandardCharsets.UTF_8));
        notification.setSendTime(rejectedAt);
        notification.setCreateTime(rejectedAt);

        MessageOptions options = new MessageOptions();
        options.setNeedHistory(false);
        options.setNeedUnreadCount(false);
        options.setNeedOnlinePush(true);
        options.setNeedOfflinePush(false);
        options.setNotification(true);
        notification.setOptions(options);

        DispatchPayload dispatchPayload = new DispatchPayload();
        dispatchPayload.setMsg(notification);
        dispatchPayload.setDeliveryId(eventId);
        return ServerEnvelope.chatRecv(eventId, dispatchPayload);
    }

    /**
     * 将持久化的 {@link ConversationControlEvent} 转换为在线下行信封，供补偿投递器复用。
     */
    public static ServerEnvelope toEnvelope(
            ConversationControlEvent event,
            ObjectMapper objectMapper) throws JsonProcessingException {
        if (event == null) {
            throw new IllegalArgumentException("control event must not be null");
        }
        ObjectMapper mapper = objectMapper == null ? FALLBACK_OBJECT_MAPPER : objectMapper;
        String payloadJson = isBlank(event.getPayload()) ? "{}" : event.getPayload();
        JsonNode root = mapper.readTree(payloadJson);

        String conversationId = textOrDefault(root, "conversationId", event.getConversationId());
        String clientMsgId = textOrDefault(root, "clientMsgId", "");
        String senderId = textOrDefault(root, "senderId", firstTargetUserId(event));
        long fallbackRejectedAt = event.getCreatedAt() > 0L ? event.getCreatedAt() : System.currentTimeMillis();
        long rejectedAt = longOrDefault(root, "rejectedAt", fallbackRejectedAt);
        String groupId = extractGroupId(conversationId);

        return toEnvelope(
                event.getEventId(),
                conversationId,
                clientMsgId,
                senderId,
                ChatType.GROUP,
                groupId,
                rejectedAt,
                payloadJson);
    }

    /**
     * 从规范群会话 ID（{@code g:<groupId>} 或 {@code ng:<groupId>}）提取群 ID。
     */
    public static String extractGroupId(String conversationId) {
        if (isBlank(conversationId)) {
            return null;
        }
        if (conversationId.startsWith("g:") && conversationId.length() > 2) {
            return conversationId.substring(2);
        }
        if (conversationId.startsWith("ng:") && conversationId.length() > 3) {
            return conversationId.substring(3);
        }
        return null;
    }

    private static String resolveReason(
            GroupSendPermissionCode permission,
            ErrorCode errorCode,
            String explicitReason) {
        if (!isBlank(explicitReason)) {
            return explicitReason;
        }
        if (permission != null && permission != GroupSendPermissionCode.ALLOWED) {
            return permission.getDesc();
        }
        return errorCode.getDesc();
    }

    private static String firstTargetUserId(ConversationControlEvent event) {
        if (event.getTargetUserIds() == null || event.getTargetUserIds().isEmpty()) {
            return null;
        }
        return event.getTargetUserIds().get(0);
    }

    private static String textOrDefault(JsonNode root, String fieldName, String defaultValue) {
        if (root != null && root.isObject()) {
            JsonNode node = root.get(fieldName);
            if (node != null && node.isTextual() && !node.asText().isBlank()) {
                return node.asText();
            }
        }
        return defaultValue;
    }

    private static long longOrDefault(JsonNode root, String fieldName, long defaultValue) {
        if (root != null && root.isObject()) {
            JsonNode node = root.get(fieldName);
            if (node != null && node.isNumber()) {
                return node.asLong();
            }
        }
        return defaultValue;
    }

    private static String nonNull(String value) {
        return value == null ? "" : value;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
