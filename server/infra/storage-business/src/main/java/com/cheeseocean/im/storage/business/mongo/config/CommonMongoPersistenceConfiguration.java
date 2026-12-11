package com.cheeseocean.im.storage.business.mongo.config;

import com.cheeseocean.im.storage.business.mongo.transaction.MongoPersistenceTransactionExecutor;
import com.cheeseocean.im.common.core.business.transaction.PersistenceTransactionExecutor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.data.mongodb.autoconfigure.DataMongoAutoConfiguration;
import org.springframework.boot.mongodb.autoconfigure.MongoAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.core.env.Environment;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 业务域 Mongo 持久化适配器自动装配，注册 {@code common-core} 业务仓储实现与统一事务执行器。
 *
 * <p>使用 {@code @ConditionalOnClass} 而非 {@code @ConditionalOnBean}，避免单机全量装配时扫描早于
 * {@code MongoAutoConfiguration} 导致仓储 Bean 漏注册。</p>
 *
 * @author xxxcrel
 */
@AutoConfiguration(after = {MongoAutoConfiguration.class, DataMongoAutoConfiguration.class})
@ConditionalOnClass(MongoTemplate.class)
@ComponentScan(
        basePackages = "com.cheeseocean.im.storage.business.mongo.impl",
        useDefaultFilters = false,
        includeFilters = @ComponentScan.Filter(
                type = FilterType.REGEX,
                pattern = "com\\.cheeseocean\\.im\\.storage\\.business\\.mongo\\.impl\\..*"
        )
)
public class CommonMongoPersistenceConfiguration {

    /**
     * 统一持久化事务执行器。
     *
     * <p>不向容器无条件暴露 {@link MongoTransactionManager} Bean，避免任何 {@code @Transactional}
     * 旁路在单机/all-in-one 模式下隐式开启 Mongo 事务。</p>
     */
    @Bean
    @ConditionalOnMissingBean
    public PersistenceTransactionExecutor persistenceTransactionExecutor(
            MongoDatabaseFactory databaseFactory,
            Environment environment) {
        boolean enabled = resolveTransactionsEnabled(environment);
        if (!enabled) {
            return new MongoPersistenceTransactionExecutor(null, false);
        }
        TransactionTemplate transactionTemplate = new TransactionTemplate(new MongoTransactionManager(databaseFactory));
        return new MongoPersistenceTransactionExecutor(transactionTemplate, true);
    }

    static boolean resolveTransactionsEnabled(Environment environment) {
        Boolean configured = environment.getProperty("cheeseim.mongo.transactions-enabled", Boolean.class);
        if (configured != null) {
            return configured;
        }
        return "cluster".equalsIgnoreCase(environment.getProperty("cheeseim.runtime.mode"));
    }
}
