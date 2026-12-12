package com.cheeseocean.im.storage.jdbc.config;

import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import javax.sql.DataSource;

/**
 * 关系型历史/业务存储 HikariDataSource 统一工厂。
 *
 * @author xxxcrel
 */
public final class StorageJdbcDataSourceFactory {

    private StorageJdbcDataSourceFactory() {
    }

    public static HikariDataSource createBusinessDataSource(
            SqlDialect dialect,
            StorageJdbcProperties properties,
            String poolName) {
        String jdbcUrl = properties.getUrl();
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            throw new IllegalStateException(
                    "cheeseim.storage." + dialect.engineType().getCode()
                            + ".url must be configured when business storage is "
                            + dialect.engineType().getCode());
        }
        HikariDataSource dataSource = buildDataSource(dialect, properties, jdbcUrl, poolName);
        if (properties.isSchemaInitEnabled()) {
            initializeSchema(dataSource, dialect.businessSchemaLocation());
        }
        return dataSource;
    }

    public static HikariDataSource createHistoryDataSource(
            SqlDialect dialect,
            StorageJdbcProperties properties,
            String poolName) {
        String jdbcUrl = properties.effectiveHistoryUrl();
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            throw new IllegalStateException(
                    "cheeseim.storage." + dialect.engineType().getCode()
                            + ".url (or history-url) must be configured when history storage is "
                            + dialect.engineType().getCode());
        }
        HikariDataSource dataSource = buildDataSource(dialect, properties, jdbcUrl, poolName);
        if (properties.isSchemaInitEnabled()) {
            initializeSchema(dataSource, dialect.historySchemaLocation());
        }
        return dataSource;
    }

    /**
     * 在给定数据源上执行幂等建表脚本。
     */
    public static void initializeSchema(DataSource dataSource, String schemaLocation) {
        ResourceDatabasePopulator populator =
                new ResourceDatabasePopulator(new ClassPathResource(schemaLocation));
        populator.execute(dataSource);
    }

    private static HikariDataSource buildDataSource(
            SqlDialect dialect,
            StorageJdbcProperties properties,
            String jdbcUrl,
            String poolName) {
        HikariConfig config = new HikariConfig();
        config.setPoolName(poolName);
        config.setJdbcUrl(jdbcUrl);
        String driver = properties.getDriverClassName();
        config.setDriverClassName(
                (driver == null || driver.isBlank()) ? dialect.defaultDriverClassName() : driver);
        if (properties.getUsername() != null) {
            config.setUsername(properties.getUsername());
        }
        if (properties.getPassword() != null) {
            config.setPassword(properties.getPassword());
        }
        int maxPool = Math.max(1, properties.getMaximumPoolSize());
        config.setMaximumPoolSize(maxPool);
        config.setMinimumIdle(Math.max(0, Math.min(properties.getMinimumIdle(), maxPool)));
        config.setConnectionTimeout(Math.max(1_000L, properties.getConnectionTimeoutMs()));
        config.setIdleTimeout(Math.max(10_000L, properties.getIdleTimeoutMs()));
        config.setMaxLifetime(Math.max(30_000L, properties.getMaxLifetimeMs()));
        dialect.configureDataSource(config, properties);
        return new HikariDataSource(config);
    }
}
