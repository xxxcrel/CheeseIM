package com.cheeseocean.im.common.core.storage;

import org.springframework.core.env.Environment;

/**
 * 支持的持久化存储引擎枚举。
 *
 * <p>解析优先级：{@code cheeseim.storage.<domain>.type} &gt; {@code cheeseim.storage.type} &gt; {@code mongo}。</p>
 *
 * @author xxxcrel
 */
public enum StorageEngineType {

    MONGO("mongo", "MongoDB"),
    POSTGRES("postgres", "PostgreSQL"),
    MYSQL("mysql", "MySQL");

    public static final String GLOBAL_TYPE_PROPERTY = "cheeseim.storage.type";

    private final String code;
    private final String desc;

    StorageEngineType(String code, String desc) {
        this.code = code;
        this.desc = desc;
    }

    public String getCode() {
        return code;
    }

    public String getDesc() {
        return desc;
    }

    public static StorageEngineType fromCode(String code) {
        if (code == null || code.isBlank()) {
            return MONGO;
        }
        String normalized = code.trim().toLowerCase();
        for (StorageEngineType type : values()) {
            if (type.code.equals(normalized)) {
                return type;
            }
        }
        throw new IllegalArgumentException("Unsupported storage engine type: " + code);
    }

    /**
     * 解析指定存储平面的生效引擎；域级配置优先于全局 {@code cheeseim.storage.type}，均未配置时默认 {@link #MONGO}。
     */
    public static StorageEngineType resolve(Environment environment, StorageDomain domain) {
        if (environment == null || domain == null) {
            return MONGO;
        }
        String domainValue = environment.getProperty(domain.propertyKey());
        if (domainValue != null && !domainValue.isBlank()) {
            return fromCode(domainValue);
        }
        String globalValue = environment.getProperty(GLOBAL_TYPE_PROPERTY);
        if (globalValue != null && !globalValue.isBlank()) {
            return fromCode(globalValue);
        }
        return MONGO;
    }

    /**
     * 判断当前环境中是否存在任意存储平面（业务域或历史域）启用了指定存储引擎。
     */
    public static boolean isAnyDomainUsing(Environment environment, StorageEngineType engine) {
        if (engine == null) {
            return false;
        }
        for (StorageDomain domain : StorageDomain.values()) {
            if (resolve(environment, domain) == engine) {
                return true;
            }
        }
        return false;
    }
}
