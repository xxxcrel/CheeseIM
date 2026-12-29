package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.enums.GroupMemberRoleEnum;
import com.cheeseocean.im.common.api.enums.GroupStatusEnum;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.enums.HandleResultEnum;
import com.cheeseocean.im.common.api.enums.NeedVerificationEnum;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import org.jooq.Field;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * 业务 JDBC 仓储公共 SQL 辅助工具（占位符、分片、安全动态 SET 白名单、LIKE 转义与死锁有界重试）。
 *
 * @author xxxcrel
 */
public final class JdbcSqlSupport {

    public static final int IN_CLAUSE_CHUNK_SIZE = 500;
    public static final int BATCH_WRITE_CHUNK_SIZE = 200;
    private static final int MAX_DEADLOCK_RETRIES = 3;
    private static final int MAX_UPSERT_RETRIES = 6;

    private JdbcSqlSupport() {
    }

    public static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    public static String placeholders(int count) {
        return String.join(",", Collections.nCopies(count, "?"));
    }

    public static List<String> distinctNonBlank(Collection<String> values) {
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

    public static <T> List<List<T>> chunked(Collection<T> items) {
        return chunked(items, IN_CLAUSE_CHUNK_SIZE);
    }

    public static <T> List<List<T>> chunked(Collection<T> items, int chunkSize) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        int size = Math.max(1, chunkSize);
        List<T> list = items instanceof List<T> l ? l : new ArrayList<>(items);
        List<List<T>> chunks = new ArrayList<>((list.size() + size - 1) / size);
        for (int i = 0; i < list.size(); i += size) {
            chunks.add(list.subList(i, Math.min(list.size(), i + size)));
        }
        return chunks;
    }

    public static String containsLikePattern(String keyword) {
        String escaped = keyword
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
        return "%" + escaped.toLowerCase() + "%";
    }

    public static Object normalizeFieldValue(Object value) {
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
     * 按白名单映射构造 jOOQ 类型安全更新字段映射，拒绝未知字段防止注入或列漂移。
     */
    public static Map<Field<?>, Object> buildJooqUpdateMap(
            Map<String, Object> fields,
            Map<String, Field<?>> allowedFields) {
        Map<Field<?>, Object> updates = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : fields.entrySet()) {
            String key = entry.getKey();
            if (key == null) {
                continue;
            }
            Field<?> field = allowedFields.get(key);
            if (field == null) {
                throw new IllegalArgumentException("Unsupported update field: " + key);
            }
            updates.put(field, normalizeFieldValue(entry.getValue()));
        }
        return updates;
    }

    /**
     * 针对独立短事务的死锁/序列化冲突（SQLState 40001 / 40P01）执行最多 3 次带抖动的有界重试；
     * 若当前已处于外层活跃事务内，则不吞异常而交由外层统一回滚。
     */
    public static <T> T executeWithDeadlockRetry(Supplier<T> action) {
        int attempt = 0;
        while (true) {
            try {
                return action.get();
            } catch (RuntimeException ex) {
                attempt++;
                if (attempt >= MAX_DEADLOCK_RETRIES
                        || TransactionSynchronizationManager.isActualTransactionActive()
                        || !isRetryableDeadlock(ex)) {
                    throw ex;
                }
                sleepBackoffMillis(attempt);
            }
        }
    }

    public static void executeWithDeadlockRetry(Runnable action) {
        executeWithDeadlockRetry(() -> {
            action.run();
            return null;
        });
    }

    /**
     * 针对独立短事务内的幂等 upsert（单调水位 / 首次累加插入）执行有界重试，
     * 除死锁外亦覆盖非推测插入引擎（如 H2 MERGE）在首次并发插入时的主键冲突（SQLState 23505）。
     */
    public static <T> T executeWithUpsertRetry(Supplier<T> action) {
        int attempt = 0;
        while (true) {
            try {
                return action.get();
            } catch (RuntimeException ex) {
                attempt++;
                if (attempt >= MAX_UPSERT_RETRIES
                        || TransactionSynchronizationManager.isActualTransactionActive()
                        || (!isRetryableDeadlock(ex) && !isDuplicateKey(ex))) {
                    throw ex;
                }
                sleepBackoffMillis(attempt);
            }
        }
    }

    public static void executeWithUpsertRetry(Runnable action) {
        executeWithUpsertRetry(() -> {
            action.run();
            return null;
        });
    }

    public static boolean isDuplicateKey(Throwable ex) {
        Throwable cursor = ex;
        int depth = 0;
        while (cursor != null && depth++ < 8) {
            if (cursor instanceof DuplicateKeyException) {
                return true;
            }
            if (cursor instanceof SQLException sqlEx
                    && ("23505".equals(sqlEx.getSQLState()) || sqlEx.getErrorCode() == 1062)) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    public static boolean isRetryableDeadlock(Throwable ex) {
        Throwable cursor = ex;
        int depth = 0;
        while (cursor != null && depth++ < 8) {
            if (cursor instanceof PessimisticLockingFailureException) {
                return true;
            }
            if (cursor instanceof SQLException sqlEx) {
                String state = sqlEx.getSQLState();
                if ("40001".equals(state) || "40P01".equals(state)) {
                    return true;
                }
                int errorCode = sqlEx.getErrorCode();
                if (errorCode == 1213 || errorCode == 1205) {
                    return true;
                }
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static void sleepBackoffMillis(int attempt) {
        long sleepMs = ThreadLocalRandom.current().nextLong(5L * attempt, 15L * attempt + 1L);
        try {
            Thread.sleep(sleepMs);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
