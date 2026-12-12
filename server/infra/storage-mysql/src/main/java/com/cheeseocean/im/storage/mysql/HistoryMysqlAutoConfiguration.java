package com.cheeseocean.im.storage.mysql;

import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.storage.ConditionalOnStorageEngine;
import com.cheeseocean.im.common.core.storage.StorageDomain;
import com.cheeseocean.im.common.core.storage.StorageEngineType;
import com.cheeseocean.im.common.core.storage.StorageHealthProbe;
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

import javax.sql.DataSource;

/**
 * MySQL 历史存储自动装配。
 *
 * <p>仅当历史存储引擎解析为 {@link StorageEngineType#MYSQL} 时激活，默认 Mongo 模式下零副作用；
 * 若业务域同样使用 MySQL 且未显式配置独立 {@code history-url}，直接复用业务连接池。</p>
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
            @Qualifier(BusinessMysqlAutoConfiguration.DATA_SOURCE_BEAN)
            ObjectProvider<DataSource> sharedBusinessDataSource) {
        DataSource shared = sharedBusinessDataSource.getIfAvailable();
        if (shared != null && !properties.hasDedicatedHistoryUrl()) {
            if (properties.isSchemaInitEnabled()) {
                StorageJdbcDataSourceFactory.initializeSchema(
                        shared,
                        MysqlSqlDialect.INSTANCE.historySchemaLocation());
            }
            return StorageJdbcRuntime.borrowed(shared);
        }
        HikariDataSource dedicated = StorageJdbcDataSourceFactory.createHistoryDataSource(
                MysqlSqlDialect.INSTANCE,
                properties,
                "cheeseim-history-mysql");
        return StorageJdbcRuntime.owned(dedicated);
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
            @Qualifier(RUNTIME_BEAN) StorageJdbcRuntime runtime) {
        return new JdbcStorageHealthProbe(
                "history:mysql",
                StorageEngineType.MYSQL,
                runtime.jdbcTemplate());
    }
}
