package com.cheeseocean.im.common.core.storage;

/**
 * 单个激活存储引擎平面的就绪探针结果。
 *
 * @param component 平面与引擎标识（如 {@code business:postgres}、{@code history:postgres}）
 * @param engine    存储引擎类型
 * @param up        是否健康就绪
 * @param detail    简明状态或错误说明
 * @author xxxcrel
 */
public record StorageHealthStatus(
        String component,
        StorageEngineType engine,
        boolean up,
        String detail
) {
    public static StorageHealthStatus up(String component, StorageEngineType engine) {
        return new StorageHealthStatus(component, engine, true, "OK");
    }

    public static StorageHealthStatus down(String component, StorageEngineType engine, String detail) {
        return new StorageHealthStatus(component, engine, false, detail == null ? "DOWN" : detail);
    }
}
