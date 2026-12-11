package com.cheeseocean.im.common.api.enums;

/**
 * 离线推送单用户尝试的持久化状态机枚举。
 *
 * <p>状态按 {@code serverMsgId + userId} 持久化于 Redis HASH，结合租约与 ownerToken 实现可恢复重试与并发隔离。</p>
 *
 * @author xxxcrel
 */
public enum PushAttemptState implements IEnum {

    CLAIMED("CLAIMED", "已持有租约"),
    RETRYABLE_FAILED("RETRYABLE_FAILED", "可重试失败"),
    AMBIGUOUS("AMBIGUOUS", "发送结果模糊"),
    SUCCEEDED("SUCCEEDED", "推送成功"),
    SKIPPED("SKIPPED", "业务跳过"),
    TERMINAL_FAILED("TERMINAL_FAILED", "最终失败"),
    CANCELLED("CANCELLED", "已取消");

    private final String code;
    private final String desc;

    PushAttemptState(String code, String desc) {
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

    public boolean isTerminal() {
        return this == SUCCEEDED || this == SKIPPED || this == TERMINAL_FAILED || this == CANCELLED;
    }

    public static PushAttemptState fromCode(String code) {
        if (code == null) {
            return null;
        }
        for (PushAttemptState value : values()) {
            if (value.code.equals(code)) {
                return value;
            }
        }
        return null;
    }
}
