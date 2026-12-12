package com.cheeseocean.im.storage.jdbc.config;

import com.zaxxer.hikari.HikariDataSource;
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
 * <p>当历史域与业务域同引擎且未配置独立 {@code history-url} 时，历史域借用业务连接池，
 * 销毁时仅由独占方关闭连接池。</p>
 *
 * @author xxxcrel
 */
public final class StorageJdbcRuntime implements DisposableBean {

    private final DataSource dataSource;
    private final JdbcTemplate jdbcTemplate;
    private final PlatformTransactionManager transactionManager;
    private final TransactionTemplate transactionTemplate;
    private final boolean owned;

    private StorageJdbcRuntime(DataSource dataSource, boolean owned) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.jdbcTemplate = new JdbcTemplate(dataSource);
        this.transactionManager = new DataSourceTransactionManager(dataSource);
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.owned = owned;
    }

    public static StorageJdbcRuntime owned(HikariDataSource dataSource) {
        return new StorageJdbcRuntime(dataSource, true);
    }

    public static StorageJdbcRuntime borrowed(DataSource dataSource) {
        return new StorageJdbcRuntime(dataSource, false);
    }

    public DataSource dataSource() {
        return dataSource;
    }

    public JdbcTemplate jdbcTemplate() {
        return jdbcTemplate;
    }

    public PlatformTransactionManager transactionManager() {
        return transactionManager;
    }

    public TransactionTemplate transactionTemplate() {
        return transactionTemplate;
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
