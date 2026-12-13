package com.cheeseocean.im.storage.jdbc.business;

import org.jooq.BatchBindStep;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.InsertValuesStepN;
import org.jooq.Query;
import org.jooq.Table;
import org.jooq.TableField;
import org.jooq.UniqueKey;
import org.jooq.UpdatableRecord;
import org.jooq.impl.DSL;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 普通业务表 jOOQ Record CRUD 支撑工具（“单引擎、双风格”中的 Record 风格入口）。
 *
 * <p>直接基于 jOOQ 代码生成的 {@link Table} / {@link UpdatableRecord} 主键与列元数据派生跨方言幂等
 * Upsert 与冲突忽略插入语句，免去普通实体仓储手写列清单、占位符与位置绑定；高频并发与状态机仓储仍直接使用显式 DSL。</p>
 *
 * @author xxxcrel
 */
public final class JooqCrudSupport {

    private JooqCrudSupport() {
    }

    /**
     * 基于表主键与列元数据构造参数化幂等 Upsert 模板（用于构造期缓存并复用）。
     *
     * <p>冲突键自动取自 {@link Table#getPrimaryKey()}（支持单列与复合主键）；冲突更新列默认覆盖全部非主键列，
     * 并排除 {@code excludedOnUpdate} 中声明的不可变列（如 {@code create_time}、{@code membership_version}）。</p>
     */
    public static <R extends UpdatableRecord<R>> Query buildUpsertTemplate(
            DSLContext dsl,
            Table<R> table,
            Field<?>... excludedOnUpdate) {
        Objects.requireNonNull(dsl, "dsl");
        Objects.requireNonNull(table, "table");
        UniqueKey<R> pk = requirePrimaryKey(table);
        List<TableField<R, ?>> pkFields = pk.getFields();
        Field<?>[] allFields = table.fields();

        Field<?>[] placeholders = new Field<?>[allFields.length];
        for (int i = 0; i < allFields.length; i++) {
            placeholders[i] = typedNullParam(allFields[i]);
        }
        InsertValuesStepN<R> insert = dsl.insertInto(table, allFields).values(placeholders);

        Map<Field<?>, Field<?>> updateMap = buildExcludedUpdateMap(allFields, pkFields, excludedOnUpdate);
        if (updateMap.isEmpty()) {
            return JooqSupport.insertIgnore(dsl, insert, pkFields.get(0));
        }
        return insert.onConflict(pkFields).doUpdate().set(updateMap);
    }

    /**
     * 按固定分块经参数化 {@code dsl.batch(upsertTemplate)} 批量执行 Record Upsert，
     * 保持 PostgreSQL {@code reWriteBatchedInserts=true} 与 MySQL 批写优化生效。
     *
     * <p>调用方须在入参前按目标表主键升序排序 {@code records}，防止并发批写锁顺序反转。</p>
     */
    public static <R extends UpdatableRecord<R>> void upsertBatch(
            DSLContext dsl,
            Query upsertTemplate,
            List<R> records) {
        Objects.requireNonNull(dsl, "dsl");
        Objects.requireNonNull(upsertTemplate, "upsertTemplate");
        if (records == null || records.isEmpty()) {
            return;
        }
        for (List<R> chunk : JdbcSqlSupport.chunked(records, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
            BatchBindStep batch = dsl.batch(upsertTemplate);
            for (R record : chunk) {
                batch.bind(record.intoArray());
            }
            batch.execute();
        }
    }

    /**
     * 执行单条 Record 幂等 Upsert。
     */
    public static <R extends UpdatableRecord<R>> int upsert(
            DSLContext dsl,
            R record,
            Field<?>... excludedOnUpdate) {
        Objects.requireNonNull(dsl, "dsl");
        Objects.requireNonNull(record, "record");
        Table<R> table = record.getTable();
        UniqueKey<R> pk = requirePrimaryKey(table);
        List<TableField<R, ?>> pkFields = pk.getFields();
        Map<Field<?>, Field<?>> updateMap = buildExcludedUpdateMap(table.fields(), pkFields, excludedOnUpdate);
        if (updateMap.isEmpty()) {
            return JooqSupport.insertIgnore(dsl, dsl.insertInto(table).set(record), pkFields.get(0)).execute();
        }
        return dsl.insertInto(table)
                .set(record)
                .onConflict(pkFields)
                .doUpdate()
                .set(updateMap)
                .execute();
    }

    /**
     * 执行单条 Record 冲突忽略插入（MySQL 渲染为 {@code ON DUPLICATE KEY UPDATE pk = pk}，PG/H2 渲染为 {@code ON CONFLICT DO NOTHING}）。
     */
    public static <R extends UpdatableRecord<R>> int insertIgnore(DSLContext dsl, R record) {
        Objects.requireNonNull(dsl, "dsl");
        Objects.requireNonNull(record, "record");
        Table<R> table = record.getTable();
        UniqueKey<R> pk = requirePrimaryKey(table);
        return JooqSupport.insertIgnore(dsl, dsl.insertInto(table).set(record), pk.getFields().get(0)).execute();
    }

    private static <R extends UpdatableRecord<R>> UniqueKey<R> requirePrimaryKey(Table<R> table) {
        UniqueKey<R> pk = table.getPrimaryKey();
        if (pk == null || pk.getFields().isEmpty()) {
            throw new IllegalStateException("Table has no primary key: " + table.getName());
        }
        return pk;
    }

    private static <T> Field<T> typedNullParam(Field<T> field) {
        return DSL.val((T) null, field.getDataType());
    }

    private static <R extends UpdatableRecord<R>> Map<Field<?>, Field<?>> buildExcludedUpdateMap(
            Field<?>[] allFields,
            List<TableField<R, ?>> pkFields,
            Field<?>... excludedOnUpdate) {
        Set<String> skipNames = new HashSet<>(pkFields.size() + (excludedOnUpdate == null ? 0 : excludedOnUpdate.length));
        for (TableField<R, ?> pkField : pkFields) {
            skipNames.add(pkField.getName());
        }
        if (excludedOnUpdate != null) {
            for (Field<?> excluded : excludedOnUpdate) {
                if (excluded != null) {
                    skipNames.add(excluded.getName());
                }
            }
        }
        Map<Field<?>, Field<?>> updateMap = new LinkedHashMap<>();
        for (Field<?> field : allFields) {
            if (!skipNames.contains(field.getName())) {
                putExcluded(updateMap, field);
            }
        }
        return updateMap;
    }

    private static <T> void putExcluded(Map<Field<?>, Field<?>> updateMap, Field<T> field) {
        updateMap.put(field, DSL.excluded(field));
    }
}
