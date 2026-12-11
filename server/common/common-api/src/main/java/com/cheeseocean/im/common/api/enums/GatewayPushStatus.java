package com.cheeseocean.im.common.api.enums;

/**
 * 网关直连推流单次投递结果状态码。
 *
 * @author xxxcrel
 */
public enum GatewayPushStatus {
    DELIVERED(1, "已投递到活跃连接"),
    NO_CONN(2, "目标连接不存在"),
    UNWRITABLE(3, "连接背压不可写"),
    REJECTED(4, "网关拒绝或未就绪"),
    FAILED(5, "投递执行失败");

    private final int code;
    private final String desc;

    GatewayPushStatus(int code, String desc) {
        this.code = code;
        this.desc = desc;
    }

    public int getCode() {
        return code;
    }

    public String getDesc() {
        return desc;
    }

    public static GatewayPushStatus fromCode(int code) {
        for (GatewayPushStatus status : values()) {
            if (status.code == code) {
                return status;
            }
        }
        return FAILED;
    }
}
