package com.cheeseocean.im.storage.jdbc.table;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * 关系型表列类型安全描述符，封装列名、字段提取器、JDBC 参数绑定与结果集读取。
 *
 * <p>仅用于 {@code storage-jdbc} 持久化层内部，不侵入 {@code common-api} 领域模型，
 * 零反射完成列序对齐与空值 SQL 类型绑定。</p>
 *
 * @param <R> 持久化行模型或领域模型类型
 * @param <V> 列对应的 Java 值类型
 * @author xxxcrel
 */
public final class Column<R, V> {

    private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("^[a-z][a-z0-9_]*$");

    private final String name;
    private final int sqlType;
    private final Function<R, V> getter;
    private final JdbcValueBinder<V> binder;
    private final JdbcValueReader<V> reader;

    private Column(
            String name,
            int sqlType,
            Function<R, V> getter,
            JdbcValueBinder<V> binder,
            JdbcValueReader<V> reader) {
        if (name == null || !IDENTIFIER_PATTERN.matcher(name).matches()) {
            throw new IllegalArgumentException("Invalid SQL column identifier: " + name);
        }
        this.name = name;
        this.sqlType = sqlType;
        this.getter = Objects.requireNonNull(getter, "getter");
        this.binder = Objects.requireNonNull(binder, "binder");
        this.reader = Objects.requireNonNull(reader, "reader");
    }

    public static <R> Column<R, String> string(String name, Function<R, String> getter) {
        return new Column<>(
                name,
                Types.VARCHAR,
                getter,
                (ps, idx, value) -> {
                    if (value == null) {
                        ps.setNull(idx, Types.VARCHAR);
                    } else {
                        ps.setString(idx, value);
                    }
                },
                ResultSet::getString);
    }

    public static <R> Column<R, Integer> int32(String name, Function<R, Integer> getter) {
        return new Column<>(
                name,
                Types.INTEGER,
                getter,
                (ps, idx, value) -> {
                    if (value == null) {
                        ps.setNull(idx, Types.INTEGER);
                    } else {
                        ps.setInt(idx, value);
                    }
                },
                (rs, col) -> {
                    int value = rs.getInt(col);
                    return rs.wasNull() ? null : value;
                });
    }

    public static <R> Column<R, Long> int64(String name, Function<R, Long> getter) {
        return new Column<>(
                name,
                Types.BIGINT,
                getter,
                (ps, idx, value) -> {
                    if (value == null) {
                        ps.setNull(idx, Types.BIGINT);
                    } else {
                        ps.setLong(idx, value);
                    }
                },
                (rs, col) -> {
                    long value = rs.getLong(col);
                    return rs.wasNull() ? null : value;
                });
    }

    public static <R> Column<R, Boolean> bool(String name, Function<R, Boolean> getter) {
        return new Column<>(
                name,
                Types.BOOLEAN,
                getter,
                (ps, idx, value) -> {
                    if (value == null) {
                        ps.setNull(idx, Types.BOOLEAN);
                    } else {
                        ps.setBoolean(idx, value);
                    }
                },
                (rs, col) -> {
                    boolean value = rs.getBoolean(col);
                    return rs.wasNull() ? null : value;
                });
    }

    public static <R> Column<R, byte[]> bytes(String name, Function<R, byte[]> getter) {
        return new Column<>(
                name,
                Types.BINARY,
                getter,
                (ps, idx, value) -> {
                    if (value == null) {
                        ps.setNull(idx, Types.BINARY);
                    } else {
                        ps.setBytes(idx, value);
                    }
                },
                ResultSet::getBytes);
    }

    public String name() {
        return name;
    }

    public int sqlType() {
        return sqlType;
    }

    public V extract(R row) {
        return getter.apply(row);
    }

    public void bind(PreparedStatement ps, int index, R row) throws SQLException {
        binder.bind(ps, index, getter.apply(row));
    }

    public V read(ResultSet rs) throws SQLException {
        return reader.read(rs, name);
    }

    @Override
    public String toString() {
        return name;
    }

    @FunctionalInterface
    public interface JdbcValueBinder<V> {
        void bind(PreparedStatement ps, int index, V value) throws SQLException;
    }

    @FunctionalInterface
    public interface JdbcValueReader<V> {
        V read(ResultSet rs, String columnName) throws SQLException;
    }
}
