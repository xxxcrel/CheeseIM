package com.cheeseocean.im.storage.mysql;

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
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;

/**
 * MySQL 业务存储自动装配。
 *
 * <p>仅当当前进程启用 {@link StorageDomain#BUSINESS} 且全局存储引擎为 {@link StorageEngineType#MYSQL} 时激活。</p>
 *
 * @author xxxcrel
 */
@AutoConfiguration
@ConditionalOnStorageEngine(domain = StorageDomain.BUSINESS, engine = StorageEngineType.MYSQL)
@EnableConfigurationProperties(StorageMysqlProperties.class)
@Import(JdbcBusinessRepositoryConfiguration.class)
public class BusinessMysqlAutoConfiguration {

    static final String DATA_SOURCE_BEAN = "businessMysqlDataSource";
    static final String TRANSACTION_MANAGER_BEAN = "businessMysqlTransactionManager";

    @Bean(name = DATA_SOURCE_BEAN, destroyMethod = "close")
    @ConditionalOnMissingBean(name = DATA_SOURCE_BEAN)
    public HikariDataSource businessMysqlDataSource(StorageMysqlProperties properties) {
        return StorageJdbcDataSourceFactory.createBusinessDataSource(
                MysqlSqlDialect.INSTANCE,
                properties,
                "cheeseim-business-mysql");
    }

    @Bean(name = TRANSACTION_MANAGER_BEAN)
    @ConditionalOnMissingBean(name = TRANSACTION_MANAGER_BEAN)
    public PlatformTransactionManager businessMysqlTransactionManager(
            @Qualifier(DATA_SOURCE_BEAN) DataSource dataSource) {
        return new DataSourceTransactionManager(dataSource);
    }

    @Bean
    @ConditionalOnMissingBean(BusinessJdbcContext.class)
    public BusinessJdbcContext businessMysqlJdbcContext(
            @Qualifier(DATA_SOURCE_BEAN) DataSource dataSource,
            @Qualifier(TRANSACTION_MANAGER_BEAN) PlatformTransactionManager transactionManager,
            StorageMysqlProperties properties) {
        return new BusinessJdbcContext(
                dataSource,
                StorageJdbcDataSourceFactory.createJdbcTemplate(dataSource, properties.getQueryTimeoutSeconds()),
                transactionManager,
                MysqlSqlDialect.INSTANCE,
                properties.getTransactionTimeoutSeconds());
    }

    @Bean(name = "mysqlBusinessStorageHealthProbe")
    @ConditionalOnMissingBean(name = "mysqlBusinessStorageHealthProbe")
    public StorageHealthProbe mysqlBusinessStorageHealthProbe(
            BusinessJdbcContext context,
            StorageMysqlProperties properties) {
        return new JdbcStorageHealthProbe(
                "business:mysql",
                StorageEngineType.MYSQL,
                context.dataSource(),
                JdbcStorageHealthProbe.clampTimeout(properties.getHealthCheckTimeoutSeconds()));
    }
}
