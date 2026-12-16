package com.cheeseocean.im.common.core.objectstorage;

/**
 * 对象存储 Provider 工厂 SPI，由具体基础设施模块（如 {@code object-storage-local}、{@code object-storage-s3}）实现并注册。
 *
 * @author xxxcrel
 */
public interface ObjectStorageProviderFactory {

    /**
     * 返回本工厂支持的 {@code provider} 类型标识（如 {@code local}、{@code s3}）。
     */
    String providerId();

    /**
     * 根据逻辑 Profile 名称与配置构建对应的 {@link ObjectStorageProvider} 实例。
     */
    ObjectStorageProvider create(String profile, ObjectStorageProviderProperties properties);
}
