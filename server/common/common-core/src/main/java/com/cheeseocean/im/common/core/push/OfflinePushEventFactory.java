package com.cheeseocean.im.common.core.push;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.OfflinePushTriggerReason;
import com.cheeseocean.im.common.api.event.OfflinePushEvent;
import com.cheeseocean.im.common.core.util.ConversationIdUtil;
import com.cheeseocean.im.common.core.util.MediaContentPreviewUtil;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;

/**
 * 离线推送事件的唯一规范构造入口，保证在线投递侧与离线信箱侧共享同一字段语义。
 *
 * @author xxxcrel
 */
@Component
public class OfflinePushEventFactory {

    public OfflinePushEvent create(String userId, Message message, OfflinePushTriggerReason reason) {
        OfflinePushEvent event = new OfflinePushEvent();
        event.setUserId(userId);
        String canonicalConversationId = ConversationIdUtil.resolveCanonicalConversationId(message, userId);
        event.setConversationId(canonicalConversationId != null
                ? canonicalConversationId
                : ConversationIdUtil.buildConversationId(message));
        event.setSeq(message.getSeq());
        event.setServerMsgId(message.getServerMsgId());
        event.setSenderId(message.getSenderId());
        event.setSessionType(message.getChatType() == null ? null : message.getChatType().getCode());
        event.setContentType(message.getContentType() == null ? null : message.getContentType().getCode());
        boolean isNotification = (message.getOptions() != null
                && Boolean.TRUE.equals(message.getOptions().getNotification()))
                || ConversationIdUtil.isNotificationConversation(event.getConversationId());
        event.setNotification(isNotification);
        event.setTitle(message.getSenderId());
        event.setContent(resolvePushContent(message));
        event.setAttributes(message.getAttributes());
        event.setTriggerReason(reason);
        return event;
    }

    private static String resolvePushContent(Message message) {
        ContentType contentType = message.getContentType();
        if (contentType != null && contentType.hasAttachment()) {
            return MediaContentPreviewUtil.resolveAttachmentSummary(contentType, message.getContent());
        }
        return message.getContent() == null
                ? null
                : new String(message.getContent(), StandardCharsets.UTF_8);
    }
}
