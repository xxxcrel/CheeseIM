package com.cheeseocean.im.common.api.enums;

import java.util.Arrays;

/**
 * 运行时动态配置分组枚举，对应控制面六大可调配置分类。
 *
 * @author xxxcrel
 */
public enum RuntimeConfigGroupEnum implements IEnum {
    /** 多端登录、互踢下线与认证准入。 */
    CONNECTION_AND_AUTH(1, "多端登录与认证准入"),
    /** 聊天规则、撤回窗口与消息载荷限制。 */
    CHAT_AND_MESSAGE(2, "聊天规则与消息限制"),
    /** 富媒体上传限额与存储后台任务。 */
    MEDIA_AND_STORAGE(3, "富媒体与存储任务"),
    /** 离线推送通道与舱壁并发。 */
    OFFLINE_PUSH(4, "离线推送与舱壁"),
    /** 限流与网关权限缓存。 */
    RATE_LIMIT_AND_CACHE(5, "限流与权限缓存"),
    /** 应急止血、内容过滤与按需追踪。 */
    EMERGENCY_AND_OPS(6, "应急止血与运维开关");

    private final int code;
    private final String desc;

    RuntimeConfigGroupEnum(int code, String desc) {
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

    public static RuntimeConfigGroupEnum fromCode(int code) {
        return Arrays.stream(values())
                .filter(value -> value.code == code)
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown RuntimeConfigGroupEnum code: " + code));
    }
}
