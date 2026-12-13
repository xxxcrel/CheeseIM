package com.cheeseocean.im.storage.mysql;

import com.cheeseocean.im.common.core.storage.StorageEngineType;
import com.cheeseocean.im.storage.jdbc.config.StorageJdbcProperties;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import com.zaxxer.hikari.HikariConfig;

import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

/**
 * MySQL 8.0+ SQL 方言实现。
 *
 * <p>基于 {@code ON DUPLICATE KEY UPDATE} 提供单语句原子 upsert 与单调推进，避免 {@code INSERT IGNORE}
 * 掩盖非空/截断错误，并关闭服务端预编译（{@code useServerPrepStmts=false}）以防动态 {@code IN} 打爆
 * {@code max_prepared_stmt_count}。</p>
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
    public String insertIgnore(String table, List<String> columns, List<String> conflictColumns) {
        String anchor = (conflictColumns != null && !conflictColumns.isEmpty())
                ? conflictColumns.get(0)
                : columns.get(0);
        return insertPrefix(table, columns) + " ON DUPLICATE KEY UPDATE " + anchor + " = " + anchor;
    }

    @Override
    public String upsert(
            String table,
            List<String> columns,
            List<String> conflictColumns,
            List<String> updateColumns) {
        if (updateColumns == null || updateColumns.isEmpty()) {
            return insertIgnore(table, columns, conflictColumns);
        }
        String assignments = updateColumns.stream()
                .map(col -> col + " = VALUES(" + col + ")")
                .collect(Collectors.joining(", "));
        return insertPrefix(table, columns) + " ON DUPLICATE KEY UPDATE " + assignments;
    }

    @Override
    public String upsertMonotonicMax(
            String table,
            List<String> columns,
            List<String> conflictColumns,
            String maxColumn) {
        return insertPrefix(table, columns)
                + " ON DUPLICATE KEY UPDATE " + maxColumn + " = GREATEST(" + maxColumn + ", VALUES(" + maxColumn + "))";
    }

    @Override
    public String upsertAdd(
            String table,
            List<String> columns,
            List<String> conflictColumns,
            String addColumn) {
        return insertPrefix(table, columns)
                + " ON DUPLICATE KEY UPDATE " + addColumn + " = " + addColumn + " + VALUES(" + addColumn + ")";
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

    private static String insertPrefix(String table, List<String> columns) {
        String placeholders = String.join(", ", Collections.nCopies(columns.size(), "?"));
        return "INSERT INTO " + table + " (" + String.join(", ", columns) + ") VALUES (" + placeholders + ")";
    }
}
