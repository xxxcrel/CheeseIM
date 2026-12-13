package com.cheeseocean.im.storage.jdbc.business;

import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.InsertOnDuplicateStep;
import org.jooq.Query;
import org.jooq.Record;
import org.jooq.SQLDialect;
import org.jooq.TableField;
import org.jooq.impl.DSL;

import java.util.Objects;

/**
 * jOOQ 方言适配与公共查询条件辅助工具。
 *
 * <p>收口 PostgreSQL / MySQL / H2 在冲突忽略插入（MySQL 禁用宽泛 {@code INSERT IGNORE}，
 * 改用 {@code ON DUPLICATE KEY UPDATE pk = pk}）、不区分大小写模糊查询转义以及
 * {@code FOR UPDATE SKIP LOCKED} 上的细微差异。</p>
 *
 * @author xxxcrel
 */
public final class JooqSupport {

    private JooqSupport() {
    }

    /**
     * 将插入语句追加为唯一键冲突忽略语义：
     * MySQL 使用 {@code ON DUPLICATE KEY UPDATE pk = pk} 避免 {@code INSERT IGNORE} 掩盖非空/截断错误；
     * PostgreSQL 与 H2 使用 {@code ON CONFLICT DO NOTHING}。
     */
    public static <R extends Record, T> Query insertIgnore(
            DSLContext dsl,
            InsertOnDuplicateStep<R> insert,
            TableField<R, T> anchorField) {
        Objects.requireNonNull(dsl, "dsl");
        Objects.requireNonNull(insert, "insert");
        Objects.requireNonNull(anchorField, "anchorField");
        if (dsl.family() == SQLDialect.MYSQL) {
            return insert.onDuplicateKeyUpdate().set(anchorField, anchorField);
        }
        return insert.onConflictDoNothing();
    }

    /**
     * 构造与既有实现一致的大小写无关包含匹配条件（{@code LOWER(col) LIKE ? ESCAPE '\'}）。
     */
    public static Condition lowerContains(Field<String> field, String keyword) {
        return DSL.lower(field).like(JdbcSqlSupport.containsLikePattern(keyword), '\\');
    }

    /**
     * 归一化可空整数列值。
     */
    public static int intOrZero(Integer value) {
        return value == null ? 0 : value;
    }

    /**
     * 归一化可空长整数列值。
     */
    public static long longOrZero(Long value) {
        return value == null ? 0L : value;
    }

    /**
     * 归一化可空布尔列值。
     */
    public static boolean boolOrFalse(Boolean value) {
        return Boolean.TRUE.equals(value);
    }
}
