package com.cheeseocean.im.common.api.media;

/**
 * 异步媒体处理任务执行状态枚举。
 *
 * @author xxxcrel
 */
public enum MediaTaskStatus {

    PENDING("pending", "待执行"),
    RUNNING("running", "执行中"),
    SUCCEEDED("succeeded", "已完成"),
    FAILED("failed", "失败待重试"),
    DEAD("dead", "已耗尽重试");

    private final String code;
    private final String desc;

    MediaTaskStatus(String code, String desc) {
        this.code = code;
        this.desc = desc;
    }

    public String getCode() {
        return code;
    }

    public String getDesc() {
        return desc;
    }

    public static MediaTaskStatus fromCode(String code) {
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("MediaTaskStatus must not be blank");
        }
        String normalized = code.trim();
        for (MediaTaskStatus value : values()) {
            if (value.code.equalsIgnoreCase(normalized) || value.name().equalsIgnoreCase(normalized)) {
                return value;
            }
        }
        throw new IllegalArgumentException("Unknown MediaTaskStatus: " + code);
    }
}
