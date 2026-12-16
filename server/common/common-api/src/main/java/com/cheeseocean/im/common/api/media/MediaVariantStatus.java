package com.cheeseocean.im.common.api.media;

/**
 * 媒体衍生版本生命周期状态枚举。
 *
 * @author xxxcrel
 */
public enum MediaVariantStatus {

    PENDING("pending", "待生成"),
    AVAILABLE("available", "可用"),
    FAILED("failed", "生成失败"),
    DELETED("deleted", "已删除");

    private final String code;
    private final String desc;

    MediaVariantStatus(String code, String desc) {
        this.code = code;
        this.desc = desc;
    }

    public String getCode() {
        return code;
    }

    public String getDesc() {
        return desc;
    }

    public static MediaVariantStatus fromCode(String code) {
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("MediaVariantStatus must not be blank");
        }
        String normalized = code.trim();
        for (MediaVariantStatus value : values()) {
            if (value.code.equalsIgnoreCase(normalized) || value.name().equalsIgnoreCase(normalized)) {
                return value;
            }
        }
        throw new IllegalArgumentException("Unknown MediaVariantStatus: " + code);
    }
}
