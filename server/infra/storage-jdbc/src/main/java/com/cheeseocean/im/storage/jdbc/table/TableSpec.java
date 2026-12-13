package com.cheeseocean.im.storage.jdbc.table;

import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.RowMapper;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 关系型表结构描述符，将表名、列序、主键、参数绑定与行映射收口为单一事实源。
 *
 * <p>构造期校验表名、列名唯一性与主键归属，配合 {@link com.cheeseocean.im.storage.jdbc.dialect.SqlDialect}
 * 生成类型安全的 SQL 原语，消除手写列名清单与 {@code PreparedStatement} 下标错位。</p>
 *
 * @param <R> 持久化行模型或领域模型类型
 * @author xxxcrel
 */
public final class TableSpec<R> {

    private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("^[a-z][a-z0-9_]*$");

    private final String tableName;
    private final List<Column<R, ?>> columns;
    private final List<Column<R, ?>> primaryKey;
    private final List<Column<R, ?>> nonPrimaryKeyColumns;
    private final List<String> columnNames;
    private final List<String> primaryKeyNames;
    private final List<String> nonPrimaryKeyNames;
    private final Map<String, Column<R, ?>> columnsByName;
    private final RowMapper<R> rowMapper;
    private final String insertSql;
    private final String selectColumnsSql;
    private final String selectByPkSql;
    private final String deleteByPkSql;

    private TableSpec(
            String tableName,
            List<Column<R, ?>> columns,
            List<Column<R, ?>> primaryKey,
            RowMapper<R> rowMapper) {
        if (tableName == null || !IDENTIFIER_PATTERN.matcher(tableName).matches()) {
            throw new IllegalArgumentException("Invalid SQL table identifier: " + tableName);
        }
        if (columns == null || columns.isEmpty()) {
            throw new IllegalArgumentException("TableSpec requires at least one column: " + tableName);
        }
        if (primaryKey == null || primaryKey.isEmpty()) {
            throw new IllegalArgumentException("TableSpec requires at least one primary key column: " + tableName);
        }

        Map<String, Column<R, ?>> byName = new LinkedHashMap<>(columns.size());
        for (Column<R, ?> column : columns) {
            Objects.requireNonNull(column, "column");
            if (byName.putIfAbsent(column.name(), column) != null) {
                throw new IllegalArgumentException("Duplicate column '" + column.name() + "' in table " + tableName);
            }
        }
        Set<String> pkSet = new LinkedHashSet<>(primaryKey.size());
        for (Column<R, ?> pk : primaryKey) {
            Objects.requireNonNull(pk, "primaryKey column");
            if (byName.get(pk.name()) != pk) {
                throw new IllegalArgumentException(
                        "Primary key column '" + pk.name() + "' must be registered in columns of table " + tableName);
            }
            if (!pkSet.add(pk.name())) {
                throw new IllegalArgumentException("Duplicate primary key column '" + pk.name() + "' in table " + tableName);
            }
        }

        List<Column<R, ?>> nonPk = new ArrayList<>(columns.size() - primaryKey.size());
        for (Column<R, ?> column : columns) {
            if (!pkSet.contains(column.name())) {
                nonPk.add(column);
            }
        }

        this.tableName = tableName;
        this.columns = List.copyOf(columns);
        this.primaryKey = List.copyOf(primaryKey);
        this.nonPrimaryKeyColumns = List.copyOf(nonPk);
        this.columnNames = this.columns.stream().map(Column::name).toList();
        this.primaryKeyNames = this.primaryKey.stream().map(Column::name).toList();
        this.nonPrimaryKeyNames = this.nonPrimaryKeyColumns.stream().map(Column::name).toList();
        this.columnsByName = Collections.unmodifiableMap(byName);
        this.rowMapper = rowMapper;

        String columnList = String.join(", ", this.columnNames);
        String placeholders = String.join(", ", Collections.nCopies(this.columnNames.size(), "?"));
        String pkWhere = this.primaryKeyNames.stream()
                .map(col -> col + " = ?")
                .collect(Collectors.joining(" AND "));
        this.insertSql = "INSERT INTO " + tableName + " (" + columnList + ") VALUES (" + placeholders + ")";
        this.selectColumnsSql = "SELECT " + columnList + " FROM " + tableName + " ";
        this.selectByPkSql = this.selectColumnsSql + "WHERE " + pkWhere;
        this.deleteByPkSql = "DELETE FROM " + tableName + " WHERE " + pkWhere;
    }

    public static <R> Builder<R> builder(String tableName) {
        return new Builder<>(tableName);
    }

    public String tableName() {
        return tableName;
    }

    public List<Column<R, ?>> columns() {
        return columns;
    }

    public List<Column<R, ?>> primaryKey() {
        return primaryKey;
    }

    public List<Column<R, ?>> nonPrimaryKeyColumns() {
        return nonPrimaryKeyColumns;
    }

    public List<String> columnNames() {
        return columnNames;
    }

    public List<String> primaryKeyNames() {
        return primaryKeyNames;
    }

    public List<String> nonPrimaryKeyNames() {
        return nonPrimaryKeyNames;
    }

    public RowMapper<R> rowMapper() {
        if (rowMapper == null) {
            throw new IllegalStateException("No RowMapper configured on TableSpec " + tableName);
        }
        return rowMapper;
    }

    public String insertSql() {
        return insertSql;
    }

    /**
     * 返回以空格结尾的 {@code SELECT c1, c2, ... FROM table } 前缀，便于拼接 {@code WHERE}/{@code ORDER BY}。
     */
    public String selectFromSql() {
        return selectColumnsSql;
    }

    public String selectByPkSql() {
        return selectByPkSql;
    }

    public String deleteByPkSql() {
        return deleteByPkSql;
    }

    /**
     * 校验列属于本表并返回其列名。
     */
    public String requireColumnName(Column<?, ?> column) {
        Objects.requireNonNull(column, "column");
        Column<R, ?> registered = columnsByName.get(column.name());
        if (registered != column) {
            throw new IllegalArgumentException(
                    "Column '" + column.name() + "' does not belong to table " + tableName);
        }
        return column.name();
    }

    /**
     * 校验列集合全部属于本表并返回有序列名列表。
     */
    public List<String> requireColumnNames(List<? extends Column<?, ?>> subset) {
        if (subset == null || subset.isEmpty()) {
            return List.of();
        }
        List<String> names = new ArrayList<>(subset.size());
        for (Column<?, ?> column : subset) {
            names.add(requireColumnName(column));
        }
        return List.copyOf(names);
    }

    /**
     * 按表定义列序绑定整行参数（1-based），带精确 JDBC SQL 类型。
     */
    public void bindAll(PreparedStatement ps, R row) throws SQLException {
        Objects.requireNonNull(row, "row");
        for (int i = 0; i < columns.size(); i++) {
            columns.get(i).bind(ps, i + 1, row);
        }
    }

    /**
     * 构造单行写入的 {@link PreparedStatementSetter}。
     */
    public PreparedStatementSetter setter(R row) {
        Objects.requireNonNull(row, "row");
        return ps -> bindAll(ps, row);
    }

    /**
     * 构造批量写入的 {@link BatchPreparedStatementSetter}。
     */
    public BatchPreparedStatementSetter batchSetter(List<R> rows) {
        Objects.requireNonNull(rows, "rows");
        return new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                bindAll(ps, rows.get(i));
            }

            @Override
            public int getBatchSize() {
                return rows.size();
            }
        };
    }

    public static final class Builder<R> {

        private final String tableName;
        private final List<Column<R, ?>> columns = new ArrayList<>();
        private final List<Column<R, ?>> primaryKey = new ArrayList<>();
        private RowMapper<R> rowMapper;

        private Builder(String tableName) {
            this.tableName = tableName;
        }

        public <V> Builder<R> pk(Column<R, V> column) {
            columns.add(column);
            primaryKey.add(column);
            return this;
        }

        public <V> Builder<R> column(Column<R, V> column) {
            columns.add(column);
            return this;
        }

        public Builder<R> rowMapper(RowMapper<R> rowMapper) {
            this.rowMapper = rowMapper;
            return this;
        }

        public TableSpec<R> build() {
            return new TableSpec<>(tableName, columns, primaryKey, rowMapper);
        }
    }
}
