package com.cheeseocean.im.postdesk.model;

/**
 * 用户自助托管 Bot 生命周期状态枚举。
 *
 * @author xxxcrel
 */
public enum UserBotStatusEnum {
    /** 活跃可用，允许连接并接收触发。 */
    ACTIVE(1, "active"),
    /** 拥有者已暂停共享，停止响应群内他人触发。 */
    PAUSED(2, "paused"),
    /** 已永久吊销并封禁。 */
    REVOKED(3, "revoked");

    private final int code;
    private final String desc;

    UserBotStatusEnum(int code, String desc) {
        this.code = code;
        this.desc = desc;
    }

    public int getCode() {
        return code;
    }

    public String getDesc() {
        return desc;
    }

    public static UserBotStatusEnum fromCode(int code) {
        for (UserBotStatusEnum value : values()) {
            if (value.code == code) {
                return value;
            }
        }
        return ACTIVE;
    }

    public static UserBotStatusEnum fromDesc(String desc) {
        if (desc == null || desc.isBlank()) {
            return null;
        }
        String normalized = desc.trim().toLowerCase();
        for (UserBotStatusEnum value : values()) {
            if (value.desc.equals(normalized)) {
                return value;
            }
        }
        return null;
    }
}
