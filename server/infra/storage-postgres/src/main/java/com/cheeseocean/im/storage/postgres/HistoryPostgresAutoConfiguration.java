package com.cheeseocean.im.storage.postgres;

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
 * PostgreSQL 历史存储自动装配。
 *
 * <p>仅当历史存储引擎解析为 {@link StorageEngineType#POSTGRES} 时激活，默认 Mongo 模式下零副作用；
 * 若业务域同样使用 PostgreSQL 且未显式配置独立 {@code history-url}，直接复用业务连接池。</p>
 *
 * @author xxxcrel
 */
@AutoConfiguration(after = BusinessPostgresAutoConfiguration.class)
@ConditionalOnStorageEngine(domain = StorageDomain.HISTORY, engine = StorageEngineType.POSTGRES)
@EnableConfigurationProperties(StoragePostgresProperties.class)
public class HistoryPostgresAutoConfiguration {

    static final String RUNTIME_BEAN = "historyPostgresRuntime";

    @Bean(name = RUNTIME_BEAN)
    @ConditionalOnMissingBean(name = RUNTIME_BEAN)
    public StorageJdbcRuntime historyPostgresRuntime(
            StoragePostgresProperties properties,
            @Qualifier(BusinessPostgresAutoConfiguration.DATA_SOURCE_BEAN)
            ObjectProvider<DataSource> sharedBusinessDataSource) {
        DataSource shared = sharedBusinessDataSource.getIfAvailable();
        if (shared != null && !properties.hasDedicatedHistoryUrl()) {
            if (properties.isSchemaInitEnabled()) {
                StorageJdbcDataSourceFactory.initializeSchema(
                        shared,
                        PostgresSqlDialect.INSTANCE.historySchemaLocation());
            }
            return StorageJdbcRuntime.borrowed(shared);
        }
        HikariDataSource dedicated = StorageJdbcDataSourceFactory.createHistoryDataSource(
                PostgresSqlDialect.INSTANCE,
                properties,
                "cheeseim-history-postgres");
        return StorageJdbcRuntime.owned(dedicated);
    }

    @Bean
    @ConditionalOnMissingBean(MessageHistoryRepository.class)
    public MessageHistoryRepository postgresMessageHistoryRepository(
            @Qualifier(RUNTIME_BEAN) StorageJdbcRuntime runtime,
            ObjectMapper objectMapper) {
        return new JdbcMessageHistoryRepository(
                runtime.jdbcTemplate(),
                runtime.transactionTemplate(),
                objectMapper,
                PostgresSqlDialect.INSTANCE);
    }

    @Bean(name = "postgresHistoryStorageHealthProbe")
    @ConditionalOnMissingBean(name = "postgresHistoryStorageHealthProbe")
    public StorageHealthProbe postgresHistoryStorageHealthProbe(
            @Qualifier(RUNTIME_BEAN) StorageJdbcRuntime runtime) {
        return new JdbcStorageHealthProbe(
                "history:postgres",
                StorageEngineType.POSTGRES,
                runtime.jdbcTemplate());
    }
}
