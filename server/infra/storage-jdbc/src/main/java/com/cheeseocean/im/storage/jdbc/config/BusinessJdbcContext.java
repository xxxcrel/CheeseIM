package com.cheeseocean.im.storage.jdbc.config;

import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.Objects;

/**
 * 业务域 JDBC 公共装配上下文，避免与历史域数据源/事务管理器发生 Bean 注入歧义。
 *
 * @author xxxcrel
 */
public record BusinessJdbcContext(
        DataSource dataSource,
        JdbcTemplate jdbcTemplate,
        TransactionTemplate transactionTemplate,
        SqlDialect dialect
) {
    public BusinessJdbcContext {
        Objects.requireNonNull(dataSource, "dataSource");
        Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        Objects.requireNonNull(transactionTemplate, "transactionTemplate");
        Objects.requireNonNull(dialect, "dialect");
    }
}
