package com.cheeseocean.im.common.core.storage;

import org.springframework.core.env.Environment;

/**
 * 支持的在线持久化存储引擎枚举。
 *
 * <p>在线存储遵循整站同构原则，统一由 {@code cheeseim.storage.type} 决定（默认 {@code mongo}）；
 * 若遗留域级属性与全局或另一域冲突则启动期 fail-fast，拒绝跨内核运行期混搭。</p>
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
     * 解析当前环境全局生效的单一在线存储引擎；检测到跨内核异构配置时立即抛异常。
     */
    public static StorageEngineType resolve(Environment environment) {
        if (environment == null) {
            return MONGO;
        }
        String globalRaw = environment.getProperty(GLOBAL_TYPE_PROPERTY);
        StorageEngineType global = (globalRaw != null && !globalRaw.isBlank()) ? fromCode(globalRaw) : null;

        StorageEngineType explicitDomainEngine = null;
        StorageDomain explicitDomain = null;
        for (StorageDomain candidate : StorageDomain.values()) {
            String raw = environment.getProperty(candidate.propertyKey());
            if (raw == null || raw.isBlank()) {
                continue;
            }
            StorageEngineType parsed = fromCode(raw);
            if (global != null && parsed != global) {
                throw new IllegalStateException(
                        "Heterogeneous online storage engines are not supported: "
                                + GLOBAL_TYPE_PROPERTY + "=" + global.code + ", "
                                + candidate.propertyKey() + "=" + parsed.code);
            }
            if (explicitDomainEngine != null && explicitDomain != null && parsed != explicitDomainEngine) {
                throw new IllegalStateException(
                        "Heterogeneous online storage engines are not supported: "
                                + explicitDomain.propertyKey() + "=" + explicitDomainEngine.code + ", "
                                + candidate.propertyKey() + "=" + parsed.code);
            }
            explicitDomainEngine = parsed;
            explicitDomain = candidate;
        }
        if (global != null) {
            return global;
        }
        if (explicitDomainEngine != null) {
            return explicitDomainEngine;
        }
        return MONGO;
    }

    /**
     * 解析指定存储平面的生效引擎（与全局同构引擎一致，保留方法签名供条件判定与调用方复用）。
     */
    public static StorageEngineType resolve(Environment environment, StorageDomain domain) {
        return resolve(environment);
    }

    /**
     * 判断当前进程是否至少启用了一个存储域且全局在线存储引擎为指定类型。
     */
    public static boolean isAnyDomainUsing(Environment environment, StorageEngineType engine) {
        if (engine == null || !StorageDomain.hasAnyEnabled(environment)) {
            return false;
        }
        return resolve(environment) == engine;
    }
}
