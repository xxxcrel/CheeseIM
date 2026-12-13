package com.cheeseocean.im.storage.mysql;

import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.storage.ConditionalOnStorageEngine;
import com.cheeseocean.im.common.core.storage.StorageDomain;
import com.cheeseocean.im.common.core.storage.StorageEngineType;
import com.cheeseocean.im.common.core.storage.StorageHealthProbe;
import com.cheeseocean.im.storage.jdbc.config.BusinessJdbcContext;
import com.cheeseocean.im.storage.jdbc.config.JdbcStorageHealthProbe;
import com.cheeseocean.im.storage.jdbc.config.StorageJdbcDataSourceFactory;
import com.cheeseocean.im.storage.jdbc.config.StorageJdbcRuntime;
import com.cheeseocean.im.storage.jdbc.history.JdbcMessageHistoryRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * MySQL 历史存储自动装配。
 *
 * <p>仅当当前进程启用 {@link StorageDomain#HISTORY} 且全局存储引擎为 {@link StorageEngineType#MYSQL} 时激活；
 * 未显式配置独立 {@code history.url} 时复用业务连接池与事务管理器，并合并就绪探针避免重复探活。</p>
 *
 * @author xxxcrel
 */
@AutoConfiguration(after = BusinessMysqlAutoConfiguration.class)
@ConditionalOnStorageEngine(domain = StorageDomain.HISTORY, engine = StorageEngineType.MYSQL)
@EnableConfigurationProperties(StorageMysqlProperties.class)
public class HistoryMysqlAutoConfiguration {

    static final String RUNTIME_BEAN = "historyMysqlRuntime";

    @Bean(name = RUNTIME_BEAN)
    @ConditionalOnMissingBean(name = RUNTIME_BEAN)
    public StorageJdbcRuntime historyMysqlRuntime(
            StorageMysqlProperties properties,
            ObjectProvider<BusinessJdbcContext> sharedBusinessContext) {
        BusinessJdbcContext shared = sharedBusinessContext.getIfAvailable();
        if (shared != null && !properties.hasDedicatedHistoryUrl()) {
            if (properties.isSchemaInitEnabled()) {
                StorageJdbcDataSourceFactory.initializeSchema(
                        shared.dataSource(),
                        MysqlSqlDialect.INSTANCE.historySchemaLocation());
            }
            return StorageJdbcRuntime.borrowed(shared);
        }
        HikariDataSource dedicated = StorageJdbcDataSourceFactory.createHistoryDataSource(
                MysqlSqlDialect.INSTANCE,
                properties,
                "cheeseim-history-mysql");
        return StorageJdbcRuntime.owned(
                dedicated,
                properties.getQueryTimeoutSeconds(),
                properties.getTransactionTimeoutSeconds());
    }

    @Bean
    @ConditionalOnMissingBean(MessageHistoryRepository.class)
    public MessageHistoryRepository mysqlMessageHistoryRepository(
            @Qualifier(RUNTIME_BEAN) StorageJdbcRuntime runtime,
            ObjectMapper objectMapper) {
        return new JdbcMessageHistoryRepository(
                runtime.jdbcTemplate(),
                runtime.transactionTemplate(),
                objectMapper,
                MysqlSqlDialect.INSTANCE);
    }

    @Bean(name = "mysqlHistoryStorageHealthProbe")
    @ConditionalOnMissingBean(name = "mysqlHistoryStorageHealthProbe")
    public StorageHealthProbe mysqlHistoryStorageHealthProbe(
            @Qualifier(RUNTIME_BEAN) StorageJdbcRuntime runtime,
            StorageMysqlProperties properties) {
        if (!runtime.isOwned()) {
            // 同池复用时由业务域探针统一探活，避免每次 readiness 对同一数据库重复执行 SELECT 1。
            return () -> null;
        }
        return new JdbcStorageHealthProbe(
                "history:mysql",
                StorageEngineType.MYSQL,
                runtime.dataSource(),
                JdbcStorageHealthProbe.clampTimeout(properties.getHealthCheckTimeoutSeconds()));
    }
}
