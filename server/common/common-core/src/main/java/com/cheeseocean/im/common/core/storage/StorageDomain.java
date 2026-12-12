package com.cheeseocean.im.common.core.storage;

/**
 * 存储数据平面分类，支持业务存储与历史存储分别独立选择引擎。
 *
 * @author xxxcrel
 */
public enum StorageDomain {

    BUSINESS("business", "业务存储平面"),
    HISTORY("history", "历史消息存储平面");

    private final String code;
    private final String desc;

    StorageDomain(String code, String desc) {
        this.code = code;
        this.desc = desc;
    }

    public String getCode() {
        return code;
    }

    public String getDesc() {
        return desc;
    }

    public String propertyKey() {
        return "cheeseim.storage." + code + ".type";
    }

    public static StorageDomain fromCode(String code) {
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("StorageDomain code must not be blank");
        }
        String normalized = code.trim().toLowerCase();
        for (StorageDomain domain : values()) {
            if (domain.code.equals(normalized)) {
                return domain;
            }
        }
        throw new IllegalArgumentException("Unknown StorageDomain: " + code);
    }
}
