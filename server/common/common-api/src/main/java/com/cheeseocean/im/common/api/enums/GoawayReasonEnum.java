package com.cheeseocean.im.common.api.enums;

/**
 * 服务端长连接平滑迁移通知（{@code SERVER_GOAWAY(38)}）原因码。
 *
 * @author xxxcrel
 */
public enum GoawayReasonEnum implements IEnum {

    NODE_DRAINING(1, "节点下线排空"),
    LOAD_REBALANCE(2, "连接负载再均衡");

    private final int code;
    private final String desc;

    GoawayReasonEnum(int code, String desc) {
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

    public static GoawayReasonEnum fromCode(int code) {
        for (GoawayReasonEnum value : values()) {
            if (value.code == code) {
                return value;
            }
        }
        return NODE_DRAINING;
    }
}
