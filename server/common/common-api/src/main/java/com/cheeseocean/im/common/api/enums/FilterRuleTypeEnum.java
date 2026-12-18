package com.cheeseocean.im.common.api.enums;

import java.util.Arrays;

/**
 * 消息内容过滤规则匹配类型枚举。
 *
 * @author xxxcrel
 */
public enum FilterRuleTypeEnum implements IEnum {
    /** Aho-Corasick 多模关键词匹配。 */
    KEYWORD(1, "关键词"),
    /** RE2J 线性正则表达式匹配。 */
    REGEX(2, "正则表达式");

    private final int code;
    private final String desc;

    FilterRuleTypeEnum(int code, String desc) {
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

    public static FilterRuleTypeEnum fromCode(int code) {
        return Arrays.stream(values())
                .filter(value -> value.code == code)
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown FilterRuleTypeEnum code: " + code));
    }
}
