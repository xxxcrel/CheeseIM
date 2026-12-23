package com.cheeseocean.im.postmaster.history;

import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.MessagePreviewType;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.cheeseocean.im.common.core.i18n.DisplayMessageResolver;
import com.cheeseocean.im.common.core.util.MediaContentPreviewUtil;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;

/**
 * 历史消息预览解析器。
 *
 * @author xxxcrel
 */
@Component
public class MessagePreviewResolver {

    private static final DisplayMessageResolver RESOLVER = DisplayMessageResolver.defaultResolver();

    public Preview resolve(MessageSlot slot, String viewerUserId) {
        if (slot == null) {
            return new Preview(null, null);
        }
        Integer contentType = slot.getContentType();
        if (contentType != null) {
            if (contentType == ContentType.SYSTEM_NOTIFY.getCode()) {
                return new Preview(
                        RESOLVER.resolve(DisplayMessageResolver.KEY_PREVIEW_SYSTEM, "System notification"),
                        MessagePreviewType.SYSTEM);
            }
            if (contentType == ContentType.REVOKE_NOTIFY.getCode()) {
                String text = viewerUserId != null && viewerUserId.equals(slot.getSenderId())
                        ? RESOLVER.resolve(DisplayMessageResolver.KEY_PREVIEW_REVOKE_SELF, "You recalled a message")
                        : RESOLVER.resolve(DisplayMessageResolver.KEY_PREVIEW_REVOKE_PEER, "Recalled a message");
                return new Preview(text, MessagePreviewType.REVOKE);
            }
            ContentType resolvedType = tryResolveContentType(contentType);
            if (resolvedType != null && resolvedType.hasAttachment()) {
                byte[] rawBytes = MediaContentPreviewUtil.toUtf8Bytes(slot.getContent());
                String summary = MediaContentPreviewUtil.resolveAttachmentSummary(resolvedType, rawBytes);
                MessagePreviewType previewType = MediaContentPreviewUtil.resolvePreviewType(resolvedType);
                return new Preview(summary, previewType);
            }
        }
        return new Preview(normalizeContent(slot.getContent()), MessagePreviewType.TEXT);
    }

    private static ContentType tryResolveContentType(int code) {
        try {
            return ContentType.fromCode(code);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    public static String normalizeContent(Object content) {
        if (content == null) {
            return null;
        }
        if (content instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return String.valueOf(content);
    }

    public record Preview(String text, MessagePreviewType type) {
    }
}
