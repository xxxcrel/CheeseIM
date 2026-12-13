package com.cheeseocean.im.storage.jdbc.table;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.sql.PreparedStatement;
import java.sql.Types;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TableSpecTest {

    private record SampleRow(String id, String tenant, Long count, Integer status, Boolean active) {
    }

    private static final Column<SampleRow, String> COL_ID = Column.string("id", SampleRow::id);
    private static final Column<SampleRow, String> COL_TENANT = Column.string("tenant_id", SampleRow::tenant);
    private static final Column<SampleRow, Long> COL_COUNT = Column.int64("total_count", SampleRow::count);
    private static final Column<SampleRow, Integer> COL_STATUS = Column.int32("status_code", SampleRow::status);
    private static final Column<SampleRow, Boolean> COL_ACTIVE = Column.bool("is_active", SampleRow::active);

    private static final TableSpec<SampleRow> SAMPLE_TABLE = TableSpec.<SampleRow>builder("im_sample")
            .pk(COL_ID)
            .pk(COL_TENANT)
            .column(COL_COUNT)
            .column(COL_STATUS)
            .column(COL_ACTIVE)
            .build();

    @Test
    void shouldExposeColumnsPrimaryKeysAndSqlClausesInOrder() {
        assertThat(SAMPLE_TABLE.tableName()).isEqualTo("im_sample");
        assertThat(SAMPLE_TABLE.columnNames())
                .containsExactly("id", "tenant_id", "total_count", "status_code", "is_active");
        assertThat(SAMPLE_TABLE.primaryKeyNames()).containsExactly("id", "tenant_id");
        assertThat(SAMPLE_TABLE.nonPrimaryKeyNames()).containsExactly("total_count", "status_code", "is_active");
        assertThat(SAMPLE_TABLE.selectFromSql())
                .isEqualTo("SELECT id, tenant_id, total_count, status_code, is_active FROM im_sample ");
        assertThat(SAMPLE_TABLE.selectByPkSql())
                .isEqualTo("SELECT id, tenant_id, total_count, status_code, is_active FROM im_sample WHERE id = ? AND tenant_id = ?");
        assertThat(SAMPLE_TABLE.deleteByPkSql())
                .isEqualTo("DELETE FROM im_sample WHERE id = ? AND tenant_id = ?");
    }

    @Test
    void shouldRejectForeignColumnsDuplicateColumnsAndInvalidIdentifiers() {
        Column<SampleRow, String> foreign = Column.string("id", SampleRow::id);
        assertThatThrownBy(() -> SAMPLE_TABLE.requireColumnName(foreign))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("does not belong");

        assertThatThrownBy(() -> TableSpec.<SampleRow>builder("im_dup")
                .pk(COL_ID)
                .column(COL_ID)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Duplicate column");

        assertThatThrownBy(() -> Column.string("BAD-NAME", SampleRow::id))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid SQL column identifier");

        assertThatThrownBy(() -> TableSpec.<SampleRow>builder("BadTable")
                .pk(COL_ID)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid SQL table identifier");
    }

    @Test
    void shouldBindAllColumnsInCanonicalOrderIncludingTypedNulls() throws Exception {
        Map<Integer, Object> bound = new LinkedHashMap<>();
        PreparedStatement ps = (PreparedStatement) Proxy.newProxyInstance(
                TableSpecTest.class.getClassLoader(),
                new Class<?>[]{PreparedStatement.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "setString", "setLong", "setInt", "setBoolean" -> bound.put((Integer) args[0], args[1]);
                        case "setNull" -> bound.put((Integer) args[0], "NULL:" + args[1]);
                        default -> {
                        }
                    }
                    return null;
                });

        SAMPLE_TABLE.bindAll(ps, new SampleRow("r1", "t1", null, 2, Boolean.TRUE));

        assertThat(bound).containsExactly(
                Map.entry(1, "r1"),
                Map.entry(2, "t1"),
                Map.entry(3, "NULL:" + Types.BIGINT),
                Map.entry(4, 2),
                Map.entry(5, Boolean.TRUE)
        );
        assertThat(SAMPLE_TABLE.requireColumnNames(List.of(COL_COUNT, COL_STATUS)))
                .containsExactly("total_count", "status_code");
    }
}
