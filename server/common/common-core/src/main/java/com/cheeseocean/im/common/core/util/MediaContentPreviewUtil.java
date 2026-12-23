package com.cheeseocean.im.common.core.util;

import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.MessagePreviewType;
import com.cheeseocean.im.common.core.i18n.DisplayMessageResolver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;

/**
 * 富媒体消息预览文案与附件 ID 解析辅助，供会话预览（{@code postmaster}）与离线推送（{@code postbox}/{@code postman}）共享统一口径。
 *
 * @author xxxcrel
 */
public final class MediaContentPreviewUtil {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final DisplayMessageResolver RESOLVER = DisplayMessageResolver.defaultResolver();
    private static final int MAX_PREVIEW_FILENAME_LENGTH = 48;

    private MediaContentPreviewUtil() {
    }

    /**
     * 按内容类型生成友好的富媒体摘要文案；非富媒体类型返回 {@code null}。
     */
    public static String resolveAttachmentSummary(ContentType contentType, byte[] rawContent) {
        if (contentType == null || !contentType.hasAttachment()) {
            return null;
        }
        return switch (contentType) {
            case IMAGE -> RESOLVER.resolve(DisplayMessageResolver.KEY_PREVIEW_IMAGE, "[Image]");
            case VOICE -> RESOLVER.resolve(DisplayMessageResolver.KEY_PREVIEW_VOICE, "[Voice]");
            case VIDEO -> RESOLVER.resolve(DisplayMessageResolver.KEY_PREVIEW_VIDEO, "[Video]");
            case FILE -> formatFileSummary(extractJsonField(rawContent, "fileName"));
            default -> null;
        };
    }

    /**
     * 映射富媒体 {@link ContentType} 到会话列表 {@link MessagePreviewType}；非富媒体返回 {@code null}。
     */
    public static MessagePreviewType resolvePreviewType(ContentType contentType) {
        if (contentType == null || !contentType.hasAttachment()) {
            return null;
        }
        return switch (contentType) {
            case IMAGE -> MessagePreviewType.IMAGE;
            case VOICE -> MessagePreviewType.VOICE;
            case VIDEO -> MessagePreviewType.VIDEO;
            case FILE -> MessagePreviewType.FILE;
            default -> null;
        };
    }

    /**
     * 从富媒体消息的 JSON 载荷提取指定文本字段；非合法 JSON 或缺失时返回 {@code null}。
     */
    public static String extractJsonField(byte[] rawContent, String fieldName) {
        if (rawContent == null || rawContent.length == 0 || fieldName == null || fieldName.isBlank()) {
            return null;
        }
        try {
            JsonNode root = OBJECT_MAPPER.readTree(rawContent);
            if (root == null || !root.isObject()) {
                return null;
            }
            JsonNode node = root.get(fieldName);
            if (node == null || !node.isTextual()) {
                return null;
            }
            String value = node.asText();
            return value == null || value.isBlank() ? null : value.trim();
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * 重载：从字符串形式内容中提取字段（兼容历史槽位以 String 存储的场景）。
     */
    public static byte[] toUtf8Bytes(Object content) {
        if (content == null) {
            return null;
        }
        if (content instanceof byte[] bytes) {
            return bytes;
        }
        return String.valueOf(content).getBytes(StandardCharsets.UTF_8);
    }

    private static String formatFileSummary(String fileName) {
        String fileLabel = RESOLVER.resolve(DisplayMessageResolver.KEY_PREVIEW_FILE, "[File]");
        if (fileName == null || fileName.isBlank()) {
            return fileLabel;
        }
        String sanitized = fileName.replaceAll("[\\r\\n\\t\\p{Cntrl}]", "").trim();
        if (sanitized.isEmpty()) {
            return fileLabel;
        }
        if (sanitized.length() > MAX_PREVIEW_FILENAME_LENGTH) {
            sanitized = sanitized.substring(0, MAX_PREVIEW_FILENAME_LENGTH) + "...";
        }
        return fileLabel + " " + sanitized;
    }
}
