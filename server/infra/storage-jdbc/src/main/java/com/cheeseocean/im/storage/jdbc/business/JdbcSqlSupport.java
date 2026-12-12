package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.enums.GroupMemberRoleEnum;
import com.cheeseocean.im.common.api.enums.GroupStatusEnum;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.enums.HandleResultEnum;
import com.cheeseocean.im.common.api.enums.NeedVerificationEnum;
import com.cheeseocean.im.common.api.enums.ReceiveOption;

import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 业务 JDBC 仓储公共 SQL 辅助工具（占位符、分片、安全动态 SET 白名单与 LIKE 转义）。
 *
 * @author xxxcrel
 */
final class JdbcSqlSupport {

    static final int IN_CLAUSE_CHUNK_SIZE = 500;

    private JdbcSqlSupport() {
    }

    static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    static String placeholders(int count) {
        return String.join(",", Collections.nCopies(count, "?"));
    }

    static List<String> distinctNonBlank(Collection<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        Set<String> set = new LinkedHashSet<>();
        for (String value : values) {
            if (!isBlank(value)) {
                set.add(value);
            }
        }
        return new ArrayList<>(set);
    }

    static <T> List<List<T>> chunked(Collection<T> items) {
        List<T> list = new ArrayList<>(items);
        List<List<T>> chunks = new ArrayList<>();
        for (int i = 0; i < list.size(); i += IN_CLAUSE_CHUNK_SIZE) {
            chunks.add(list.subList(i, Math.min(list.size(), i + IN_CLAUSE_CHUNK_SIZE)));
        }
        return chunks;
    }

    static String containsLikePattern(String keyword) {
        String escaped = keyword
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
        return "%" + escaped.toLowerCase() + "%";
    }

    static Object normalizeFieldValue(Object value) {
        if (value instanceof GroupMemberRoleEnum v) {
            return v.getCode();
        }
        if (value instanceof HandleResultEnum v) {
            return v.getCode();
        }
        if (value instanceof GroupStatusEnum v) {
            return v.getCode();
        }
        if (value instanceof GroupTypeEnum v) {
            return v.getCode();
        }
        if (value instanceof NeedVerificationEnum v) {
            return v.getCode();
        }
        if (value instanceof ReceiveOption v) {
            return v.getCode();
        }
        return value;
    }

    /**
     * 按白名单映射构造参数化 {@code SET col1 = ?, col2 = ?} 片段，拒绝未知字段防止 SQL 注入。
     */
    static DynamicSetClause buildDynamicSet(Map<String, Object> fields, Map<String, String> allowedColumns) {
        List<String> assignments = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        for (Map.Entry<String, Object> entry : fields.entrySet()) {
            String key = entry.getKey();
            if (key == null) {
                continue;
            }
            String column = allowedColumns.get(key);
            if (column == null) {
                throw new IllegalArgumentException("Unsupported update field: " + key);
            }
            assignments.add(column + " = ?");
            params.add(normalizeFieldValue(entry.getValue()));
        }
        return new DynamicSetClause(String.join(", ", assignments), params);
    }

    /**
     * 筛选批量 {@code INSERT IGNORE / ON CONFLICT DO NOTHING} 中未插入（已存在或驱动返回 {@code SUCCESS_NO_INFO}）的记录，
     * 供后续执行条件 {@code UPDATE} 完成跨方言 upsert。
     */
    static <T> List<T> filterNotInserted(List<T> items, int[] counts) {
        List<T> existing = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            int updated = i < counts.length ? counts[i] : 0;
            if (updated == 0 || updated == Statement.SUCCESS_NO_INFO) {
                existing.add(items.get(i));
            }
        }
        return existing;
    }

    record DynamicSetClause(String sql, List<Object> params) {
    }
}
