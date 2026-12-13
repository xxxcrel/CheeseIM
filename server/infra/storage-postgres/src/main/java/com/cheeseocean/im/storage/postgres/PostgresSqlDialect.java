package com.cheeseocean.im.storage.postgres;

import com.cheeseocean.im.common.core.storage.StorageEngineType;
import com.cheeseocean.im.storage.jdbc.config.StorageJdbcProperties;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import com.zaxxer.hikari.HikariConfig;

import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

/**
 * PostgreSQL SQL 方言实现，基于 {@code ON CONFLICT} 原语提供单语句原子 upsert、单调推进与超时治理。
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
    public String insertIgnore(String table, List<String> columns, List<String> conflictColumns) {
        return insertPrefix(table, columns) + " ON CONFLICT DO NOTHING";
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
                .map(col -> col + " = EXCLUDED." + col)
                .collect(Collectors.joining(", "));
        return insertPrefix(table, columns)
                + " ON CONFLICT (" + String.join(", ", conflictColumns) + ") DO UPDATE SET "
                + assignments;
    }

    @Override
    public String upsertMonotonicMax(
            String table,
            List<String> columns,
            List<String> conflictColumns,
            String maxColumn) {
        return insertPrefix(table, columns)
                + " ON CONFLICT (" + String.join(", ", conflictColumns) + ") DO UPDATE SET "
                + maxColumn + " = GREATEST(" + table + "." + maxColumn + ", EXCLUDED." + maxColumn + ")";
    }

    @Override
    public String upsertAdd(
            String table,
            List<String> columns,
            List<String> conflictColumns,
            String addColumn) {
        return insertPrefix(table, columns)
                + " ON CONFLICT (" + String.join(", ", conflictColumns) + ") DO UPDATE SET "
                + addColumn + " = " + table + "." + addColumn + " + EXCLUDED." + addColumn;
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
        int connectSeconds = (int) Math.max(1L, Math.ceil(properties.getConnectionTimeoutMs() / 1_000.0d));
        config.addDataSourceProperty("connectTimeout", String.valueOf(connectSeconds));
        if (properties.getSocketTimeoutSeconds() > 0) {
            config.addDataSourceProperty("socketTimeout", String.valueOf(properties.getSocketTimeoutSeconds()));
        }
        if (properties.getLockTimeoutMs() > 0L) {
            config.addDataSourceProperty("options", "-c lock_timeout=" + properties.getLockTimeoutMs());
        }
    }

    private static String insertPrefix(String table, List<String> columns) {
        String placeholders = String.join(", ", Collections.nCopies(columns.size(), "?"));
        return "INSERT INTO " + table + " (" + String.join(", ", columns) + ") VALUES (" + placeholders + ")";
    }
}
