package com.cheeseocean.im.common.api.media;

import com.cheeseocean.im.common.api.enums.IEnum;

import java.util.Arrays;
import java.util.Locale;

/**
 * 媒体上传会话状态枚举。
 *
 * @author xxxcrel
 */
public enum MediaUploadSessionStatus implements IEnum {
    /** 会话开放中，允许上传或提交完成。 */
    OPEN(1, "进行中"),
    /** 已完成上传并转为可用。 */
    COMPLETED(2, "已完成"),
    /** 已主动取消。 */
    ABORTED(3, "已取消"),
    /** 已过期。 */
    EXPIRED(4, "已过期");

    private final int code;
    private final String desc;

    MediaUploadSessionStatus(int code, String desc) {
        this.code = code;
        this.desc = desc;
    }

    public int getCode() {
        return code;
    }

    @Override
    public String getDesc() {
        return desc;
    }

    public static MediaUploadSessionStatus fromCode(int code) {
        return Arrays.stream(values())
                .filter(value -> value.code == code)
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown MediaUploadSessionStatus code: " + code));
    }

    public static MediaUploadSessionStatus fromName(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("MediaUploadSessionStatus name must not be blank");
        }
        return MediaUploadSessionStatus.valueOf(name.trim().toUpperCase(Locale.ROOT));
    }
}
