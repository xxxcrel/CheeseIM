package com.cheeseocean.im.common.api.media;

/**
 * 异步媒体处理任务类型枚举。
 *
 * @author xxxcrel
 */
public enum MediaTaskType {

    IMAGE_THUMBNAIL("image_thumbnail", "图片缩略图生成"),
    MEDIA_RECONCILE("media_reconcile", "对象存储一致性对账");

    private final String code;
    private final String desc;

    MediaTaskType(String code, String desc) {
        this.code = code;
        this.desc = desc;
    }

    public String getCode() {
        return code;
    }

    public String getDesc() {
        return desc;
    }

    public static MediaTaskType fromCode(String code) {
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("MediaTaskType must not be blank");
        }
        String normalized = code.trim();
        for (MediaTaskType value : values()) {
            if (value.code.equalsIgnoreCase(normalized) || value.name().equalsIgnoreCase(normalized)) {
                return value;
            }
        }
        throw new IllegalArgumentException("Unknown MediaTaskType: " + code);
    }
}
