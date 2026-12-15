package com.cheeseocean.im.storage.postgres;

import com.cheeseocean.im.common.core.storage.StorageEngineType;
import com.cheeseocean.im.storage.jdbc.config.StorageJdbcProperties;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import com.zaxxer.hikari.HikariConfig;
import org.jooq.SQLDialect;

/**
 * PostgreSQL 方言实现，绑定 {@link SQLDialect#POSTGRES} 并配置驱动批写重写、连接/查询/锁超时参数。
 *
 * @author xxxcrel
 */
public final class PostgresSqlDialect implements SqlDialect {

    public static final PostgresSqlDialect INSTANCE = new PostgresSqlDialect();

    private PostgresSqlDialect() {
    }

    @Override
    public StorageEngineType engineType() {
        return StorageEngineType.POSTGRES;
    }

    @Override
    public SQLDialect jooqDialect() {
        return SQLDialect.POSTGRES;
    }

    @Override
    public String defaultDriverClassName() {
        return "org.postgresql.Driver";
    }

    @Override
    public String historySchemaLocation() {
        return "schema-history-postgres.sql";
    }

    @Override
    public String businessSchemaLocation() {
        return "schema-business-postgres.sql";
    }

    @Override
    public void configureDataSource(HikariConfig config, StorageJdbcProperties properties) {
        String url = config.getJdbcUrl();
        if (url != null && url.startsWith("jdbc:h2:")) {
            return;
        }
        if (properties.isRewriteBatchedInserts()) {
            config.addDataSourceProperty("reWriteBatchedInserts", "true");
        }
        if (properties.getPrepareThreshold() >= 0) {
            config.addDataSourceProperty("prepareThreshold", String.valueOf(properties.getPrepareThreshold()));
        }
        int connectSeconds = (int) Math.max(1L, Math.ceil(properties.getConnectionTimeoutMs() / 1_000.0d));
        config.addDataSourceProperty("connectTimeout", String.valueOf(connectSeconds));
        if (properties.getSocketTimeoutSeconds() > 0) {
            config.addDataSourceProperty("socketTimeout", String.valueOf(properties.getSocketTimeoutSeconds()));
        }
        if (properties.getLockTimeoutMs() > 0L) {
            config.addDataSourceProperty("options", "-c lock_timeout=" + properties.getLockTimeoutMs());
        }
    }
}
