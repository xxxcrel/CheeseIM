package com.cheeseocean.im.storage.jdbc.config;

import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import com.zaxxer.hikari.HikariDataSource;
import org.jooq.DSLContext;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.Objects;

/**
 * JDBC 运行时句柄，区分独占连接池与复用共享连接池的关闭生命周期。
 *
 * <p>当历史域与业务域同库且未配置独立 {@code history.url} 时，历史域直接复用业务域连接池与事务管理器，
 * 销毁时仅由独占方关闭连接池。</p>
 *
 * @author xxxcrel
 */
public final class StorageJdbcRuntime implements DisposableBean {

    private final DataSource dataSource;
    private final JdbcTemplate jdbcTemplate;
    private final DSLContext dsl;
    private final PlatformTransactionManager transactionManager;
    private final int transactionTimeoutSeconds;
    private final boolean owned;

    private StorageJdbcRuntime(
            DataSource dataSource,
            JdbcTemplate jdbcTemplate,
            DSLContext dsl,
            PlatformTransactionManager transactionManager,
            int transactionTimeoutSeconds,
            boolean owned) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.dsl = dsl;
        this.transactionManager = Objects.requireNonNull(transactionManager, "transactionManager");
        this.transactionTimeoutSeconds = transactionTimeoutSeconds;
        this.owned = owned;
    }

    public static StorageJdbcRuntime owned(HikariDataSource dataSource, SqlDialect dialect) {
        return owned(dataSource, dialect, 10, 15);
    }

    public static StorageJdbcRuntime owned(
            HikariDataSource dataSource,
            SqlDialect dialect,
            int queryTimeoutSeconds,
            int transactionTimeoutSeconds) {
        JdbcTemplate jdbcTemplate = StorageJdbcDataSourceFactory.createJdbcTemplate(dataSource, queryTimeoutSeconds);
        DSLContext dsl = StorageJdbcDataSourceFactory.createDslContext(dataSource, dialect, queryTimeoutSeconds);
        PlatformTransactionManager txManager = new DataSourceTransactionManager(dataSource);
        return new StorageJdbcRuntime(dataSource, jdbcTemplate, dsl, txManager, transactionTimeoutSeconds, true);
    }

    public static StorageJdbcRuntime borrowed(BusinessJdbcContext businessContext) {
        Objects.requireNonNull(businessContext, "businessContext");
        return new StorageJdbcRuntime(
                businessContext.dataSource(),
                businessContext.jdbcTemplate(),
                businessContext.dsl(),
                businessContext.transactionManager(),
                businessContext.transactionTimeoutSeconds(),
                false);
    }

    public static StorageJdbcRuntime borrowed(DataSource dataSource, SqlDialect dialect) {
        JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);
        DSLContext dsl = StorageJdbcDataSourceFactory.createDslContext(dataSource, dialect, 10);
        PlatformTransactionManager txManager = new DataSourceTransactionManager(dataSource);
        return new StorageJdbcRuntime(dataSource, jdbcTemplate, dsl, txManager, 15, false);
    }

    public DataSource dataSource() {
        return dataSource;
    }

    public JdbcTemplate jdbcTemplate() {
        return jdbcTemplate;
    }

    public DSLContext dsl() {
        return Objects.requireNonNull(dsl, "dsl");
    }

    public PlatformTransactionManager transactionManager() {
        return transactionManager;
    }

    public TransactionTemplate transactionTemplate() {
        return StorageJdbcDataSourceFactory.createRequiredTransactionTemplate(
                transactionManager, transactionTimeoutSeconds);
    }

    public boolean isOwned() {
        return owned;
    }

    @Override
    public void destroy() throws Exception {
        if (owned && dataSource instanceof AutoCloseable closeable) {
            closeable.close();
        }
    }
}
