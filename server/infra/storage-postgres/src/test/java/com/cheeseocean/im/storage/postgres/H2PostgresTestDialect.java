package com.cheeseocean.im.storage.postgres;

import com.cheeseocean.im.common.core.storage.StorageEngineType;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;

import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

/**
 * H2 PostgreSQL 兼容模式测试方言适配：仅将 H2 尚未支持的 {@code ON CONFLICT (cols) DO UPDATE}
 * 改写为标准 SQL {@code MERGE INTO}，不改变生产 {@link PostgresSqlDialect} 的真实 PostgreSQL 语法。
 *
 * @author xxxcrel
 */
final class H2PostgresTestDialect implements SqlDialect {

    static final H2PostgresTestDialect INSTANCE = new H2PostgresTestDialect();

    private H2PostgresTestDialect() {
    }

    @Override
    public StorageEngineType engineType() {
        return StorageEngineType.POSTGRES;
    }

    @Override
    public String defaultDriverClassName() {
        return PostgresSqlDialect.INSTANCE.defaultDriverClassName();
    }

    @Override
    public String historySchemaLocation() {
        return PostgresSqlDialect.INSTANCE.historySchemaLocation();
    }

    @Override
    public String businessSchemaLocation() {
        return PostgresSqlDialect.INSTANCE.businessSchemaLocation();
    }

    @Override
    public String insertIgnore(String table, List<String> columns, List<String> conflictColumns) {
        return PostgresSqlDialect.INSTANCE.insertIgnore(table, columns, conflictColumns);
    }

    @Override
    public String upsert(
            String table,
            List<String> columns,
            List<String> conflictColumns,
            List<String> updateColumns) {
        String setClause = updateColumns.stream()
                .map(col -> "t." + col + " = s." + col)
                .collect(Collectors.joining(", "));
        return mergeSql(table, columns, conflictColumns, setClause);
    }

    @Override
    public String upsertMonotonicMax(
            String table,
            List<String> columns,
            List<String> conflictColumns,
            String maxColumn) {
        String setClause = "t." + maxColumn + " = GREATEST(t." + maxColumn + ", s." + maxColumn + ")";
        return mergeSql(table, columns, conflictColumns, setClause);
    }

    @Override
    public String upsertAdd(
            String table,
            List<String> columns,
            List<String> conflictColumns,
            String addColumn) {
        String setClause = "t." + addColumn + " = t." + addColumn + " + s." + addColumn;
        return mergeSql(table, columns, conflictColumns, setClause);
    }

    private static String mergeSql(
            String table,
            List<String> columns,
            List<String> conflictColumns,
            String setClause) {
        String placeholders = String.join(", ", Collections.nCopies(columns.size(), "?"));
        String cols = String.join(", ", columns);
        String sourceCols = columns.stream().map(c -> "s." + c).collect(Collectors.joining(", "));
        String onClause = conflictColumns.stream()
                .map(pk -> "t." + pk + " = s." + pk)
                .collect(Collectors.joining(" AND "));
        return "MERGE INTO " + table + " t USING (VALUES (" + placeholders + ")) AS s(" + cols + ") "
                + "ON (" + onClause + ") "
                + "WHEN MATCHED THEN UPDATE SET " + setClause + " "
                + "WHEN NOT MATCHED THEN INSERT (" + cols + ") VALUES (" + sourceCols + ")";
    }
}
