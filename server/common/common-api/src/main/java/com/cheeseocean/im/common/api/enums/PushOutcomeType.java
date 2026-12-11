package com.cheeseocean.im.common.api.enums;

/**
 * 离线推送执行结果分类。
 *
 * <p>区分成功、业务抑制、可重试失败、模糊结果与最终失败，供队列消费者决定 ACK、重试或转入 DLT。</p>
 *
 * @author xxxcrel
 */
public enum PushOutcomeType implements IEnum {

    SUCCEEDED("succeeded", "推送成功"),
    SUPPRESSED("suppressed", "已抑制推送"),
    RETRYABLE_FAILED("retryable_failed", "可重试失败"),
    AMBIGUOUS("ambiguous", "发送结果模糊"),
    TERMINAL_FAILED("terminal_failed", "最终失败");

    private final String code;
    private final String desc;

    PushOutcomeType(String code, String desc) {
        this.code = code;
        this.desc = desc;
    }

    public String getCode() {
        return code;
    }

    @Override
    public String getDesc() {
        return desc;
    }

    public static PushOutcomeType fromCode(String code) {
        if (code == null) {
            return null;
        }
        for (PushOutcomeType value : values()) {
            if (value.code.equals(code)) {
                return value;
            }
        }
        return null;
    }
}
