package com.cheeseocean.im.common.core.storage;

import org.springframework.core.env.Environment;

import java.util.EnumSet;
import java.util.Set;

/**
 * 存储数据平面分类，配合进程级 {@code cheeseim.storage.enabled-domains} 控制各服务仅装配自身拥有的存储域。
 *
 * @author xxxcrel
 */
public enum StorageDomain {

    BUSINESS("business", "业务存储平面"),
    HISTORY("history", "历史消息存储平面");

    public static final String ENABLED_DOMAINS_PROPERTY = "cheeseim.storage.enabled-domains";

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

    /**
     * 解析当前进程声明启用的存储域集合。
     *
     * <p>未显式配置该属性（{@code null}）时返回全集以兼容隔离单元测试；
     * 配置为空白或 {@code none} 时返回空集，禁止无状态服务初始化任何持久化连接池。</p>
     */
    public static Set<StorageDomain> enabledDomains(Environment environment) {
        if (environment == null) {
            return EnumSet.allOf(StorageDomain.class);
        }
        String raw = environment.getProperty(ENABLED_DOMAINS_PROPERTY);
        if (raw == null) {
            return EnumSet.allOf(StorageDomain.class);
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || "none".equalsIgnoreCase(trimmed)) {
            return EnumSet.noneOf(StorageDomain.class);
        }
        EnumSet<StorageDomain> enabled = EnumSet.noneOf(StorageDomain.class);
        for (String token : trimmed.split(",")) {
            String candidate = token.trim();
            if (!candidate.isEmpty()) {
                enabled.add(fromCode(candidate));
            }
        }
        return enabled;
    }

    public static boolean isEnabled(Environment environment, StorageDomain domain) {
        return domain != null && enabledDomains(environment).contains(domain);
    }

    public static boolean hasAnyEnabled(Environment environment) {
        return !enabledDomains(environment).isEmpty();
    }
}
