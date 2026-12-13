package com.cheeseocean.im.storage.jdbc.config;

import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import org.jooq.DSLContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.Objects;

/**
 * 业务域 JDBC 公共装配上下文。
 *
 * <p>持有 {@link PlatformTransactionManager} 并按调用方派生独立 {@link TransactionTemplate}，
 * 避免全量业务仓储共享同一可变模板实例，同时支持游标号段等路径使用 {@code REQUIRES_NEW}。</p>
 *
 * @author xxxcrel
 */
public record BusinessJdbcContext(
        DataSource dataSource,
        JdbcTemplate jdbcTemplate,
        DSLContext dsl,
        PlatformTransactionManager transactionManager,
        SqlDialect dialect,
        int transactionTimeoutSeconds
) {
    public BusinessJdbcContext {
        Objects.requireNonNull(dataSource, "dataSource");
        Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        Objects.requireNonNull(dsl, "dsl");
        Objects.requireNonNull(transactionManager, "transactionManager");
        Objects.requireNonNull(dialect, "dialect");
    }

    public BusinessJdbcContext(
            DataSource dataSource,
            JdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager,
            SqlDialect dialect,
            int transactionTimeoutSeconds) {
        this(
                dataSource,
                jdbcTemplate,
                StorageJdbcDataSourceFactory.createDslContext(
                        dataSource, dialect, Math.max(0, jdbcTemplate.getQueryTimeout())),
                transactionManager,
                dialect,
                transactionTimeoutSeconds);
    }

    public TransactionTemplate transactionTemplate() {
        return StorageJdbcDataSourceFactory.createRequiredTransactionTemplate(
                transactionManager, transactionTimeoutSeconds);
    }

    public TransactionTemplate requiresNewTransactionTemplate() {
        return StorageJdbcDataSourceFactory.createRequiresNewTransactionTemplate(
                transactionManager, transactionTimeoutSeconds);
    }
}
