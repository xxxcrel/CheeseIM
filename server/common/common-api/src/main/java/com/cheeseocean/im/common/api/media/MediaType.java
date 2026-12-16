package com.cheeseocean.im.common.api.media;

import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.IEnum;

import java.util.Arrays;
import java.util.Locale;

/**
 * 媒体资源类型枚举，统一覆盖聊天富媒体附件与用户头像。
 *
 * @author xxxcrel
 */
public enum MediaType implements IEnum {
    /** 图片。 */
    IMAGE(1, "图片", ContentType.IMAGE),
    /** 语音。 */
    VOICE(2, "语音", ContentType.VOICE),
    /** 视频。 */
    VIDEO(3, "视频", ContentType.VIDEO),
    /** 普通文件。 */
    FILE(4, "文件", ContentType.FILE),
    /** 用户/群头像（独立业务资源，不作为消息附件发送）。 */
    AVATAR(5, "头像", null);

    private final int code;
    private final String desc;
    private final ContentType contentType;

    MediaType(int code, String desc, ContentType contentType) {
        this.code = code;
        this.desc = desc;
        this.contentType = contentType;
    }

    public int getCode() {
        return code;
    }

    @Override
    public String getDesc() {
        return desc;
    }

    public ContentType toContentType() {
        return contentType;
    }

    public boolean isChatAttachment() {
        return contentType != null && contentType.hasAttachment();
    }

    public static MediaType fromCode(int code) {
        return Arrays.stream(values())
                .filter(value -> value.code == code)
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown MediaType code: " + code));
    }

    public static MediaType fromName(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("MediaType name must not be blank");
        }
        String normalized = name.trim().toUpperCase(Locale.ROOT);
        if ("AUDIO".equals(normalized)) {
            return VOICE;
        }
        return MediaType.valueOf(normalized);
    }
}
