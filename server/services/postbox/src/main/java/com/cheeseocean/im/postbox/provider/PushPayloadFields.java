package com.cheeseocean.im.postbox.provider;

import com.cheeseocean.im.postbox.entity.PushMessage;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 统一构造多厂商离线推送的规范透传字段集合。
 *
 * <p>保留旧客户端读取的 {@code conversationID/messageID/senderID} 键名，同时写入规范
 * {@code conversationId/seq/groupId/messageId/senderId/conversationType} 字段供客户端点击补拉，
 * 并过滤内部队列控制属性（{@code _cheeseim_*}）。</p>
 *
 * @author xxxcrel
 */
final class PushPayloadFields {

    private static final String INTERNAL_ATTRIBUTE_PREFIX = "_cheeseim_";

    private PushPayloadFields() {
    }

    static Map<String, Object> toObjectMap(PushMessage pushMessage) {
        Map<String, Object> fields = new LinkedHashMap<>();
        if (pushMessage == null) {
            return fields;
        }
        if (pushMessage.getExtras() != null && !pushMessage.getExtras().isEmpty()) {
            for (Map.Entry<String, Object> entry : pushMessage.getExtras().entrySet()) {
                String key = entry.getKey();
                Object value = entry.getValue();
                if (key == null || value == null || key.startsWith(INTERNAL_ATTRIBUTE_PREFIX)) {
                    continue;
                }
                fields.put(key, value);
            }
        }
        putIfPresent(fields, "messageID", pushMessage.getMessageID());
        putIfPresent(fields, "messageId", pushMessage.getMessageID());
        putIfPresent(fields, "conversationID", pushMessage.getConversationID());
        putIfPresent(fields, "conversationId", pushMessage.getConversationID());
        putIfPresent(fields, "senderID", pushMessage.getSenderID());
        putIfPresent(fields, "senderId", pushMessage.getSenderID());
        putIfPresent(fields, "groupID", pushMessage.getGroupID());
        putIfPresent(fields, "groupId", pushMessage.getGroupID());
        if (pushMessage.getSeq() != null) {
            fields.put("seq", pushMessage.getSeq());
        }
        if (pushMessage.getConversationType() != null) {
            fields.put("conversationType", pushMessage.getConversationType());
        }
        if (pushMessage.getMessageType() != null) {
            fields.put("messageType", pushMessage.getMessageType());
        }
        return fields;
    }

    static Map<String, String> toStringMap(PushMessage pushMessage) {
        Map<String, Object> objectMap = toObjectMap(pushMessage);
        Map<String, String> stringMap = new LinkedHashMap<>(objectMap.size());
        for (Map.Entry<String, Object> entry : objectMap.entrySet()) {
            stringMap.put(entry.getKey(), String.valueOf(entry.getValue()));
        }
        return stringMap;
    }

    private static void putIfPresent(Map<String, Object> target, String key, String value) {
        if (value != null && !value.isBlank()) {
            target.put(key, value);
        }
    }
}
