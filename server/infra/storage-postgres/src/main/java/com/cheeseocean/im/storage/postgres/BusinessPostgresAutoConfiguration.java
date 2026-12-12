package com.cheeseocean.im.storage.postgres;

import com.cheeseocean.im.common.core.storage.ConditionalOnStorageEngine;
import com.cheeseocean.im.common.core.storage.StorageDomain;
import com.cheeseocean.im.common.core.storage.StorageEngineType;
import com.cheeseocean.im.common.core.storage.StorageHealthProbe;
import com.cheeseocean.im.storage.jdbc.config.BusinessJdbcContext;
import com.cheeseocean.im.storage.jdbc.config.JdbcBusinessRepositoryConfiguration;
import com.cheeseocean.im.storage.jdbc.config.JdbcStorageHealthProbe;
import com.cheeseocean.im.storage.jdbc.config.StorageJdbcDataSourceFactory;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;

/**
 * PostgreSQL 业务存储自动装配。
 *
 * <p>仅当业务存储引擎解析为 {@link StorageEngineType#POSTGRES} 时激活，默认 Mongo 模式下零副作用。</p>
 *
 * @author xxxcrel
 */
@AutoConfiguration
@ConditionalOnStorageEngine(domain = StorageDomain.BUSINESS, engine = StorageEngineType.POSTGRES)
@EnableConfigurationProperties(StoragePostgresProperties.class)
@Import(JdbcBusinessRepositoryConfiguration.class)
public class BusinessPostgresAutoConfiguration {

    static final String DATA_SOURCE_BEAN = "businessPostgresDataSource";
    static final String TRANSACTION_MANAGER_BEAN = "businessPostgresTransactionManager";

    @Bean(name = DATA_SOURCE_BEAN, destroyMethod = "close")
    @ConditionalOnMissingBean(name = DATA_SOURCE_BEAN)
    public HikariDataSource businessPostgresDataSource(StoragePostgresProperties properties) {
        return StorageJdbcDataSourceFactory.createBusinessDataSource(
                PostgresSqlDialect.INSTANCE,
                properties,
                "cheeseim-business-postgres");
    }

    @Bean(name = TRANSACTION_MANAGER_BEAN)
    @ConditionalOnMissingBean(name = TRANSACTION_MANAGER_BEAN)
    public PlatformTransactionManager businessPostgresTransactionManager(
            @Qualifier(DATA_SOURCE_BEAN) DataSource dataSource) {
        return new DataSourceTransactionManager(dataSource);
    }

    @Bean
    @ConditionalOnMissingBean(BusinessJdbcContext.class)
    public BusinessJdbcContext businessPostgresJdbcContext(
            @Qualifier(DATA_SOURCE_BEAN) DataSource dataSource,
            @Qualifier(TRANSACTION_MANAGER_BEAN) PlatformTransactionManager transactionManager) {
        return new BusinessJdbcContext(
                dataSource,
                new JdbcTemplate(dataSource),
                new TransactionTemplate(transactionManager),
                PostgresSqlDialect.INSTANCE);
    }

    @Bean(name = "postgresBusinessStorageHealthProbe")
    @ConditionalOnMissingBean(name = "postgresBusinessStorageHealthProbe")
    public StorageHealthProbe postgresBusinessStorageHealthProbe(BusinessJdbcContext context) {
        return new JdbcStorageHealthProbe(
                "business:postgres",
                StorageEngineType.POSTGRES,
                context.jdbcTemplate());
    }
}
