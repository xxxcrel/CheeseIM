package com.cheeseocean.im.storage.jdbc.dialect;

import com.cheeseocean.im.common.core.storage.StorageEngineType;
import com.cheeseocean.im.storage.jdbc.config.StorageJdbcProperties;
import com.zaxxer.hikari.HikariConfig;
import org.jooq.SQLDialect;

/**
 * 关系型存储方言 SPI，收口 PostgreSQL / MySQL 在 jOOQ 方言、默认驱动、DDL 路径与连接池超时参数上的差异。
 *
 * <p>SQL 语句统一由 {@code storage-jdbc} 基于 jOOQ 类型安全 DSL 按 {@link #jooqDialect()} 生成。</p>
 *
 * @author xxxcrel
 */
public interface SqlDialect {

    StorageEngineType engineType();

    /**
     * 返回对应的 jOOQ {@link SQLDialect}（PostgreSQL / MySQL）。
     */
    SQLDialect jooqDialect();

    String defaultDriverClassName();

    String historySchemaLocation();

    String businessSchemaLocation();

    /**
     * 向 Hikari 连接池附加方言专属驱动与超时参数。
     */
    default void configureDataSource(HikariConfig config, StorageJdbcProperties properties) {
    }
}
