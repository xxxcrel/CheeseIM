package com.cheeseocean.im.common.core.send;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;

import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 封装消息发送默认选项归一化逻辑，避免发送管线散落多组内容类型分支。
 *
 * @author xxxcrel
 */
public final class MessageOptionPolicy {

    private MessageOptionPolicy() {
    }

    /**
     * 基于消息内容与会话类型补齐默认选项。
     */
    public static MessageOptions fillDefaultOptions(Message message) {
        MessageOptions options = message.getOptions() == null ? new MessageOptions() : message.getOptions();
        ChatType chatType = message.getChatType();
        ContentType contentType = message.getContentType();

        applyDefault(options::getNeedHistory, options::setNeedHistory, defaultNeedHistory(contentType));
        applyDefault(options::getNeedUnreadCount, options::setNeedUnreadCount, defaultNeedUnreadCount(contentType, chatType));
        applyDefault(options::getNeedOnlinePush, options::setNeedOnlinePush, defaultNeedOnlinePush(contentType));
        applyDefault(options::getNeedOfflinePush, options::setNeedOfflinePush, defaultNeedOfflinePush(contentType));
        applyDefault(options::getNotification, options::setNotification, defaultNotification(contentType, chatType));
        message.setOptions(options);
        return options;
    }

    private static void applyDefault(
            Supplier<Boolean> getter,
            Consumer<Boolean> setter,
            boolean defaultValue) {
        if (getter.get() == null) {
            setter.accept(defaultValue);
        }
    }

    private static boolean defaultNeedHistory(ContentType contentType) {
        return !isSilentNotification(contentType);
    }

    private static boolean defaultNeedUnreadCount(ContentType contentType, ChatType chatType) {
        return !isRevokeNotify(contentType) && !isSilentNotification(contentType);
    }

    private static boolean defaultNeedOnlinePush(ContentType contentType) {
        return !isSilentNotification(contentType);
    }

    private static boolean defaultNeedOfflinePush(ContentType contentType) {
        return !isRevokeNotify(contentType) && !isNotificationContent(contentType);
    }

    private static boolean defaultNotification(ContentType contentType, ChatType chatType) {
        return chatType == ChatType.NOTIFICATION || isRevokeNotify(contentType) || isNotificationContent(contentType);
    }

    private static boolean isRevokeNotify(ContentType contentType) {
        return sameContentType(contentType, ContentType.REVOKE_NOTIFY);
    }

    private static boolean isNotificationContent(ContentType contentType) {
        return sameContentType(contentType, ContentType.SYSTEM_NOTIFY)
                || sameContentType(contentType, ContentType.FORCE_LOGOUT);
    }

    private static boolean isSilentNotification(ContentType contentType) {
        return sameContentType(contentType, ContentType.FORCE_LOGOUT);
    }

    private static boolean sameContentType(ContentType contentType, ContentType expectedType) {
        return contentType != null && contentType == expectedType;
    }
}
