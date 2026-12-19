package com.cheeseocean.im.storage.mongo.business.config;

import com.cheeseocean.im.common.core.business.transaction.PersistenceTransactionExecutor;
import com.cheeseocean.im.common.core.storage.ConditionalOnStorageEngine;
import com.cheeseocean.im.common.core.storage.StorageDomain;
import com.cheeseocean.im.common.core.storage.StorageEngineType;
import com.cheeseocean.im.common.core.storage.StorageHealthProbe;
import com.cheeseocean.im.common.core.storage.StorageHealthStatus;
import com.cheeseocean.im.storage.mongo.business.transaction.MongoPersistenceTransactionExecutor;
import com.mongodb.TransactionOptions;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.data.mongodb.autoconfigure.DataMongoAutoConfiguration;
import org.springframework.boot.mongodb.autoconfigure.MongoAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.core.env.Environment;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.concurrent.TimeUnit;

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
@ConditionalOnStorageEngine(domain = StorageDomain.BUSINESS, engine = StorageEngineType.MONGO)
@ComponentScan(
        basePackages = "com.cheeseocean.im.storage.mongo.business.impl",
        useDefaultFilters = false,
        includeFilters = @ComponentScan.Filter(
                type = FilterType.REGEX,
                pattern = "com\\.cheeseocean\\.im\\.storage\\.mongo\\.business\\.impl\\..*"
        )
)
public class BusinessMongoAutoConfiguration {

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
        TransactionOptions txOptions = TransactionOptions.builder()
                .maxCommitTime(5L, TimeUnit.SECONDS)
                .build();
        TransactionTemplate transactionTemplate =
                new TransactionTemplate(new MongoTransactionManager(databaseFactory, txOptions));
        transactionTemplate.setTimeout(10);
        return new MongoPersistenceTransactionExecutor(transactionTemplate, true);
    }

    @Bean(name = "mongoBusinessStorageHealthProbe")
    @ConditionalOnMissingBean(name = "mongoBusinessStorageHealthProbe")
    public StorageHealthProbe mongoBusinessStorageHealthProbe(
            MongoTemplate mongoTemplate,
            Environment environment) {
        validateClusterMongoUri(environment, "business");
        return () -> {
            try {
                mongoTemplate.executeCommand("{ ping: 1 }");
                return StorageHealthStatus.up("business:mongo", StorageEngineType.MONGO);
            } catch (RuntimeException ex) {
                return StorageHealthStatus.down(
                        "business:mongo",
                        StorageEngineType.MONGO,
                        "MongoDB validation failed (" + ex.getClass().getSimpleName() + ")");
            }
        };
    }

    static void validateClusterMongoUri(Environment environment, String domain) {
        if (!"cluster".equalsIgnoreCase(environment.getProperty("cheeseim.runtime.mode"))) {
            return;
        }
        String uri = environment.getProperty("spring.mongodb.uri");
        if (uri == null || uri.isBlank()) {
            throw new IllegalStateException(
                    "spring.mongodb.uri (MONGODB_URI) must be configured when cluster mode uses mongo "
                            + domain + " storage");
        }
    }

    static boolean resolveTransactionsEnabled(Environment environment) {
        Boolean configured = environment.getProperty("cheeseim.mongo.transactions-enabled", Boolean.class);
        if (configured != null) {
            return configured;
        }
        return "cluster".equalsIgnoreCase(environment.getProperty("cheeseim.runtime.mode"));
    }
}
