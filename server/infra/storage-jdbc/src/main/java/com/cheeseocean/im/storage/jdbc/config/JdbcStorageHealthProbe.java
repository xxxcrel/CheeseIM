package com.cheeseocean.im.storage.jdbc.config;

import com.cheeseocean.im.common.core.storage.StorageEngineType;
import com.cheeseocean.im.common.core.storage.StorageHealthProbe;
import com.cheeseocean.im.common.core.storage.StorageHealthStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Objects;

/**
 * 关系型存储通用就绪探针，通过轻量 {@code SELECT 1} 验证连接池与数据库可用性。
 *
 * @author xxxcrel
 */
public final class JdbcStorageHealthProbe implements StorageHealthProbe {

    private final String component;
    private final StorageEngineType engine;
    private final JdbcTemplate jdbcTemplate;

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
            return StorageHealthStatus.down(component, engine, "Unexpected validation query result: " + result);
        } catch (RuntimeException ex) {
            return StorageHealthStatus.down(
                    component,
                    engine,
                    ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
        }
    }
}
