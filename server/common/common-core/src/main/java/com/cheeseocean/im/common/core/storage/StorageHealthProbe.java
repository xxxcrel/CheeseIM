package com.cheeseocean.im.common.core.storage;

/**
 * 可插拔存储引擎就绪探针 SPI，由各激活的存储适配器按需注册。
 *
 * @author xxxcrel
 */
@FunctionalInterface
public interface StorageHealthProbe {

    StorageHealthStatus check();
}
