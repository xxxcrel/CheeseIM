package com.cheeseocean.im.common.api.media;

import java.util.Locale;

/**
 * 媒体衍生版本类型枚举，具备稳定持久化与查询 {@code code}。
 *
 * @author xxxcrel
 */
public enum MediaVariantType {

    ORIGINAL("original", "原始对象"),
    THUMBNAIL("thumbnail", "图片缩略图"),
    VIDEO_COVER("video_cover", "视频封面");

    private final String code;
    private final String desc;

    MediaVariantType(String code, String desc) {
        this.code = code;
        this.desc = desc;
    }

    public String getCode() {
        return code;
    }

    public String getDesc() {
        return desc;
    }

    public static MediaVariantType fromCode(String code) {
        if (code == null || code.isBlank()) {
            return ORIGINAL;
        }
        String normalized = code.trim().toLowerCase(Locale.ROOT);
        for (MediaVariantType value : values()) {
            if (value.code.equals(normalized) || value.name().equalsIgnoreCase(normalized)) {
                return value;
            }
        }
        throw new IllegalArgumentException("Unknown MediaVariantType: " + code);
    }
}
