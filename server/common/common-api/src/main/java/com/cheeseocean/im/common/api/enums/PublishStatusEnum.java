package com.cheeseocean.im.common.api.enums;

import java.util.Arrays;

/**
 * 控制面动态配置与过滤规则快照三态发布状态枚举。
 *
 * @author xxxcrel
 */
public enum PublishStatusEnum implements IEnum {
    /** 已落库待下发或正在下发中。 */
    PUBLISHING(1, "发布中"),
    /** 已成功下发至配置中心与目标节点。 */
    PUBLISHED(2, "已发布"),
    /** 下发失败，等待人工重试或启动对账收敛。 */
    FAILED(3, "发布失败");

    private final int code;
    private final String desc;

    PublishStatusEnum(int code, String desc) {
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

    public static PublishStatusEnum fromCode(int code) {
        return Arrays.stream(values())
                .filter(value -> value.code == code)
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown PublishStatusEnum code: " + code));
    }
}
