package com.cheeseocean.im.storage.jdbc.dialect;

import com.cheeseocean.im.common.core.storage.StorageEngineType;
import com.cheeseocean.im.storage.jdbc.config.StorageJdbcProperties;
import com.cheeseocean.im.storage.jdbc.table.Column;
import com.cheeseocean.im.storage.jdbc.table.TableSpec;
import com.zaxxer.hikari.HikariConfig;

import java.util.List;
import java.util.Objects;

/**
 * 关系型存储方言 SPI，以结构化 SQL 原语收口 PostgreSQL / MySQL 在原子 upsert、单调推进、
 * 冲突忽略与驱动超时参数上的差异。
 *
 * <p>各仓储在自身构造期基于本 SPI 缓存 SQL 文本，表列变更无需跨方言重复维护。</p>
 *
 * @author xxxcrel
 */
public interface SqlDialect {

    StorageEngineType engineType();

    String defaultDriverClassName();

    String historySchemaLocation();

    String businessSchemaLocation();

    /**
     * 构造唯一键冲突忽略插入 SQL。
     *
     * <p>PostgreSQL 使用 {@code ON CONFLICT (...) DO NOTHING}；MySQL 使用 {@code ON DUPLICATE KEY UPDATE}
     * 空更新而非 {@code INSERT IGNORE}，避免将非空违约或字段截断静默降级为 Warning。</p>
     */
    String insertIgnore(String table, List<String> columns, List<String> conflictColumns);

    /**
     * 构造单语句原子 upsert SQL，冲突时覆写 {@code updateColumns}。
     */
    String upsert(String table, List<String> columns, List<String> conflictColumns, List<String> updateColumns);

    /**
     * 构造单语句单调最大高水位 upsert SQL，冲突时执行 {@code GREATEST(col, incoming)}。
     */
    String upsertMonotonicMax(
            String table,
            List<String> columns,
            List<String> conflictColumns,
            String maxColumn);

    /**
     * 构造单语句原子累加 upsert SQL，冲突时执行 {@code col = col + incoming}。
     */
    String upsertAdd(
            String table,
            List<String> columns,
            List<String> conflictColumns,
            String addColumn);

    /**
     * 基于 {@link TableSpec} 构造按主键冲突忽略插入 SQL。
     */
    default <R> String insertIgnore(TableSpec<R> table) {
        Objects.requireNonNull(table, "table");
        return insertIgnore(table.tableName(), table.columnNames(), table.primaryKeyNames());
    }

    /**
     * 基于 {@link TableSpec} 与显式冲突列构造冲突忽略插入 SQL。
     */
    default <R> String insertIgnore(TableSpec<R> table, List<? extends Column<R, ?>> conflictColumns) {
        Objects.requireNonNull(table, "table");
        return insertIgnore(table.tableName(), table.columnNames(), table.requireColumnNames(conflictColumns));
    }

    /**
     * 基于 {@link TableSpec} 构造覆写全部非主键列的原子 upsert SQL。
     */
    default <R> String upsert(TableSpec<R> table) {
        Objects.requireNonNull(table, "table");
        return upsert(table.tableName(), table.columnNames(), table.primaryKeyNames(), table.nonPrimaryKeyNames());
    }

    /**
     * 基于 {@link TableSpec} 与指定更新列集合构造原子 upsert SQL。
     */
    default <R> String upsert(TableSpec<R> table, List<? extends Column<R, ?>> updateColumns) {
        Objects.requireNonNull(table, "table");
        return upsert(
                table.tableName(),
                table.columnNames(),
                table.primaryKeyNames(),
                table.requireColumnNames(updateColumns));
    }

    /**
     * 基于 {@link TableSpec} 与指定高水位列构造单调最大原子 upsert SQL。
     */
    default <R> String upsertMonotonicMax(TableSpec<R> table, Column<R, ?> maxColumn) {
        Objects.requireNonNull(table, "table");
        return upsertMonotonicMax(
                table.tableName(),
                table.columnNames(),
                table.primaryKeyNames(),
                table.requireColumnName(maxColumn));
    }

    /**
     * 基于 {@link TableSpec} 与指定累加列构造原子累加 upsert SQL。
     */
    default <R> String upsertAdd(TableSpec<R> table, Column<R, ?> addColumn) {
        Objects.requireNonNull(table, "table");
        return upsertAdd(
                table.tableName(),
                table.columnNames(),
                table.primaryKeyNames(),
                table.requireColumnName(addColumn));
    }

    /**
     * 构造行级跳过锁定提示片段（用于多节点并发批删与任务抢占）。
     */
    default String forUpdateSkipLocked() {
        return "FOR UPDATE SKIP LOCKED";
    }

    /**
     * 向 Hikari 连接池附加方言专属驱动与超时参数。
     */
    default void configureDataSource(HikariConfig config, StorageJdbcProperties properties) {
    }
}
