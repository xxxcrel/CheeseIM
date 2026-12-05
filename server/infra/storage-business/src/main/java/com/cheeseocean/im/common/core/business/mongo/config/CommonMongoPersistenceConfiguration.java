package com.cheeseocean.im.common.core.business.mongo.config;

import com.cheeseocean.im.common.core.business.transaction.MongoPersistenceTransactionExecutor;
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
 * Shared Mongo persistence registration for common-core owned business data.
 */
@AutoConfiguration(after = {MongoAutoConfiguration.class, DataMongoAutoConfiguration.class})
// storage-business 本身是 Mongo adapter，依赖它的运行时必然携带 MongoTemplate 类。
// 不用 ConditionalOnBean：all-in-one 的跨模块扫描可能早于 MongoAutoConfiguration 解析本类，
// 会把永久存在的 Mongo bean 误判为缺失，导致整个持久层未注册。
@ConditionalOnClass(MongoTemplate.class)
@ComponentScan(
        basePackages = "com.cheeseocean.im.common.core.business.mongo.impl",
        useDefaultFilters = false,
        includeFilters = @ComponentScan.Filter(
                type = FilterType.REGEX,
                pattern = "com\\.cheeseocean\\.im\\.common\\.core\\.business\\.mongo\\.impl\\..*"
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
