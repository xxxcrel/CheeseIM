package com.cheeseocean.im.common.api.enums;

/**
 * postmaster 与 postoffice 直连推流通道的内部帧类型。
 *
 * @author xxxcrel
 */
public enum GatewayPushFrameType {
    DELIVERY_REQ(1, "在线消息投递请求"),
    KICKOFF_REQ(2, "踢下线控制请求"),
    PUSH_RESP(3, "直连投递响应"),
    PING(4, "通道心跳请求"),
    PONG(5, "通道心跳响应"),
    DELIVERY_BATCH_REQ(6, "批量在线消息投递请求"),
    DELIVERY_BATCH_RESP(7, "批量在线消息投递响应");

    private final int code;
    private final String desc;

    GatewayPushFrameType(int code, String desc) {
        this.code = code;
        this.desc = desc;
    }

    public int getCode() {
        return code;
    }

    public String getDesc() {
        return desc;
    }

    public static GatewayPushFrameType fromCode(int code) {
        for (GatewayPushFrameType type : values()) {
            if (type.code == code) {
                return type;
            }
        }
        throw new IllegalArgumentException("Unknown GatewayPushFrameType code: " + code);
    }
}
