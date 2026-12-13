package com.cheeseocean.im.storage.jdbc.config;

import com.cheeseocean.im.common.core.storage.StorageEngineType;
import com.cheeseocean.im.common.core.storage.StorageHealthProbe;
import com.cheeseocean.im.common.core.storage.StorageHealthStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.Objects;

/**
 * 关系型存储通用就绪探针，使用短超时独立 {@link JdbcTemplate} 执行轻量 {@code SELECT 1}，
 * 失败时仅返回脱敏错误分类与 SQLState，不泄漏 JDBC URL、主机或原始 SQL。
 *
 * @author xxxcrel
 */
public final class JdbcStorageHealthProbe implements StorageHealthProbe {

    private static final int DEFAULT_TIMEOUT_SECONDS = 2;

    private final String component;
    private final StorageEngineType engine;
    private final JdbcTemplate jdbcTemplate;

    public JdbcStorageHealthProbe(
            String component,
            StorageEngineType engine,
            DataSource dataSource,
            int timeoutSeconds) {
        this.component = Objects.requireNonNull(component, "component");
        this.engine = Objects.requireNonNull(engine, "engine");
        JdbcTemplate template = new JdbcTemplate(Objects.requireNonNull(dataSource, "dataSource"));
        template.setQueryTimeout(Math.max(1, Math.min(timeoutSeconds, 5)));
        this.jdbcTemplate = template;
    }

    public JdbcStorageHealthProbe(
            String component,
            StorageEngineType engine,
            JdbcTemplate jdbcTemplate) {
        this.component = Objects.requireNonNull(component, "component");
        this.engine = Objects.requireNonNull(engine, "engine");
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
    }

    @Override
    public StorageHealthStatus check() {
        try {
            Integer result = jdbcTemplate.queryForObject("SELECT 1", Integer.class);
            if (result != null && result == 1) {
                return StorageHealthStatus.up(component, engine);
            }
            return StorageHealthStatus.down(component, engine, "Unexpected validation query result");
        } catch (RuntimeException ex) {
            return StorageHealthStatus.down(component, engine, sanitizeFailure(ex));
        }
    }

    private static String sanitizeFailure(Throwable ex) {
        String sqlState = findSqlState(ex);
        if (sqlState != null && !sqlState.isBlank()) {
            return "Database validation failed (" + ex.getClass().getSimpleName() + ", sqlState=" + sqlState + ")";
        }
        return "Database validation failed (" + ex.getClass().getSimpleName() + ")";
    }

    private static String findSqlState(Throwable ex) {
        Throwable cursor = ex;
        int depth = 0;
        while (cursor != null && depth++ < 8) {
            if (cursor instanceof SQLException sqlEx && sqlEx.getSQLState() != null) {
                return sqlEx.getSQLState();
            }
            cursor = cursor.getCause();
        }
        return null;
    }

    public static int clampTimeout(int configuredSeconds) {
        return configuredSeconds <= 0 ? DEFAULT_TIMEOUT_SECONDS : Math.min(configuredSeconds, 5);
    }
}
