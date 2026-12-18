package com.cheeseocean.im.common.api.enums;

import java.util.Arrays;

/**
 * 消息内容过滤规则处置动作枚举。
 *
 * @author xxxcrel
 */
public enum FilterActionEnum implements IEnum {
    /** 拦截消息并释放发送幂等占位，返回 MSG_CONTENT_BLOCKED。 */
    BLOCK(1, "拦截拒发"),
    /** 放行消息并异步采样记录风控线索。 */
    MARK(2, "放行标记");

    private final int code;
    private final String desc;

    FilterActionEnum(int code, String desc) {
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

    public static FilterActionEnum fromCode(int code) {
        return Arrays.stream(values())
                .filter(value -> value.code == code)
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown FilterActionEnum code: " + code));
    }
}
