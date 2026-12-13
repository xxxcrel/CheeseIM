package com.cheeseocean.im.storage.mysql;

import com.cheeseocean.im.common.core.storage.StorageEngineType;
import com.cheeseocean.im.storage.jdbc.config.StorageJdbcProperties;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import com.zaxxer.hikari.HikariConfig;
import org.jooq.SQLDialect;

/**
 * MySQL 8.0+ 方言实现，绑定 {@link SQLDialect#MYSQL} 并配置驱动批写、UTC 会话时区与超时参数。
 *
 * <p>显式关闭服务端预编译（{@code useServerPrepStmts=false}），避免动态 {@code IN} 语句触发
 * {@code max_prepared_stmt_count} 上限。</p>
 *
 * @author xxxcrel
 */
public final class MysqlSqlDialect implements SqlDialect {

    public static final MysqlSqlDialect INSTANCE = new MysqlSqlDialect();

    private MysqlSqlDialect() {
    }

    @Override
    public StorageEngineType engineType() {
        return StorageEngineType.MYSQL;
    }

    @Override
    public SQLDialect jooqDialect() {
        return SQLDialect.MYSQL;
    }

    @Override
    public String defaultDriverClassName() {
        return "com.mysql.cj.jdbc.Driver";
    }

    @Override
    public String historySchemaLocation() {
        return "schema-history-mysql.sql";
    }

    @Override
    public String businessSchemaLocation() {
        return "schema-business-mysql.sql";
    }

    @Override
    public void configureDataSource(HikariConfig config, StorageJdbcProperties properties) {
        String url = config.getJdbcUrl();
        if (url != null && url.startsWith("jdbc:h2:")) {
            return;
        }
        config.addDataSourceProperty("useServerPrepStmts", "false");
        config.addDataSourceProperty("cachePrepStmts", "true");
        config.addDataSourceProperty("prepStmtCacheSize", "250");
        config.addDataSourceProperty("prepStmtCacheSqlLimit", "2048");
        config.addDataSourceProperty("connectionTimeZone", "UTC");
        config.addDataSourceProperty("forceConnectionTimeZoneToSession", "true");
        config.addDataSourceProperty("connectTimeout", String.valueOf(Math.max(1_000L, properties.getConnectionTimeoutMs())));
        if (properties.getSocketTimeoutSeconds() > 0) {
            config.addDataSourceProperty("socketTimeout", String.valueOf(properties.getSocketTimeoutSeconds() * 1_000L));
        }
        if (properties.getLockTimeoutMs() > 0L) {
            long lockSeconds = Math.max(1L, (long) Math.ceil(properties.getLockTimeoutMs() / 1_000.0d));
            config.addDataSourceProperty("sessionVariables", "innodb_lock_wait_timeout=" + lockSeconds);
        }
        if (properties.isRewriteBatchedInserts()) {
            config.addDataSourceProperty("rewriteBatchedStatements", "true");
        }
    }
}
