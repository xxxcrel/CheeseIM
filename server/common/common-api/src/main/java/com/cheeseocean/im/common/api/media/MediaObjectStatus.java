package com.cheeseocean.im.common.api.media;

import com.cheeseocean.im.common.api.enums.IEnum;

import java.util.Arrays;
import java.util.Locale;

/**
 * 物理媒体对象生命周期状态枚举。消息引用关系不进入本状态机。
 *
 * @author xxxcrel
 */
public enum MediaObjectStatus implements IEnum {
    /** 已创建元数据。 */
    INIT(1, "已初始化"),
    /** 正在上传。 */
    UPLOADING(2, "上传中"),
    /** 上传完成，服务端校验中。 */
    VERIFYING(3, "校验中"),
    /** 可正常访问。 */
    AVAILABLE(4, "可用"),
    /** 上传或校验失败。 */
    FAILED(5, "失败"),
    /** 上传会话已过期。 */
    EXPIRED(6, "已过期"),
    /** 正在删除。 */
    DELETING(7, "删除中"),
    /** 已删除。 */
    DELETED(8, "已删除");

    private final int code;
    private final String desc;

    MediaObjectStatus(int code, String desc) {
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

    public static MediaObjectStatus fromCode(int code) {
        return Arrays.stream(values())
                .filter(value -> value.code == code)
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown MediaObjectStatus code: " + code));
    }

    public static MediaObjectStatus fromName(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("MediaObjectStatus name must not be blank");
        }
        return MediaObjectStatus.valueOf(name.trim().toUpperCase(Locale.ROOT));
    }
}
