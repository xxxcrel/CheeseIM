package com.cheeseocean.im.storage.mongo.history;

import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.storage.ConditionalOnStorageEngine;
import com.cheeseocean.im.common.core.storage.StorageDomain;
import com.cheeseocean.im.common.core.storage.StorageEngineType;
import com.cheeseocean.im.common.core.storage.StorageHealthProbe;
import com.cheeseocean.im.common.core.storage.StorageHealthStatus;
import com.cheeseocean.im.common.core.store.sequence.conversation.ConversationSeqAllocator;
import com.cheeseocean.im.storage.mongo.business.config.BusinessMongoAutoConfiguration;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.ReadConcern;
import com.mongodb.TransactionOptions;
import com.mongodb.WriteConcern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.data.mongodb.autoconfigure.DataMongoAutoConfiguration;
import org.springframework.boot.mongodb.autoconfigure.MongoAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.concurrent.TimeUnit;

/**
 * 历史域 Mongo 持久化适配器自动装配入口。
 *
 * <p>受 {@code cheeseim.storage.enabled-domains} 包含 {@code history} 且当前引擎为 {@code mongo} 双重门控；
 * 历史提交必须使用副本集多文档事务，缺少事务配置或数据库工厂时在装配阶段失败。</p>
 *
 * @author xxxcrel
 */
@AutoConfiguration(after = {
        MongoAutoConfiguration.class,
        DataMongoAutoConfiguration.class,
        BusinessMongoAutoConfiguration.class
})
@ConditionalOnBean(MongoTemplate.class)
@ConditionalOnStorageEngine(domain = StorageDomain.HISTORY, engine = StorageEngineType.MONGO)
public class HistoryMongoAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(MessageHistoryRepository.class)
    public MessageHistoryRepository messageHistoryRepository(
            MongoTemplate mongoTemplate,
            ObjectMapper objectMapper,
            ObjectProvider<MongoDatabaseFactory> databaseFactoryProvider,
            ObjectProvider<ConversationSeqAllocator> seqAllocatorProvider,
            Environment environment) {
        ConversationSeqAllocator seqAllocator = seqAllocatorProvider.getIfAvailable(ConversationSeqAllocator::new);
        TransactionOperations transactionOperations = resolveHistoryTransactionOperations(
                mongoTemplate, databaseFactoryProvider.getIfAvailable(), environment);
        long historyRetentionMillis = resolveHistoryRetentionMillis(environment);
        return new MongoMessageHistoryRepository(
                mongoTemplate,
                objectMapper,
                transactionOperations,
                seqAllocator,
                historyRetentionMillis);
    }

    @Bean(name = "mongoHistoryStorageHealthProbe")
    @ConditionalOnMissingBean(name = {"mongoHistoryStorageHealthProbe", "mongoBusinessStorageHealthProbe"})
    public StorageHealthProbe mongoHistoryStorageHealthProbe(
            MongoTemplate mongoTemplate,
            Environment environment) {
        if ("cluster".equalsIgnoreCase(environment.getProperty("cheeseim.runtime.mode"))) {
            String uri = environment.getProperty("spring.mongodb.uri");
            if (uri == null || uri.isBlank()) {
                throw new IllegalStateException(
                        "spring.mongodb.uri (MONGODB_URI) must be configured when cluster mode uses mongo history storage");
            }
        }
        return () -> {
            try {
                mongoTemplate.executeCommand("{ ping: 1 }");
                return StorageHealthStatus.up("history:mongo", StorageEngineType.MONGO);
            } catch (RuntimeException ex) {
                return StorageHealthStatus.down(
                        "history:mongo",
                        StorageEngineType.MONGO,
                        "MongoDB validation failed (" + ex.getClass().getSimpleName() + ")");
            }
        };
    }

    static TransactionOperations resolveHistoryTransactionOperations(
            MongoTemplate mongoTemplate,
            MongoDatabaseFactory providedFactory,
            Environment environment) {
        if (!resolveTransactionsEnabled(environment)) {
            throw new IllegalStateException(
                    "Mongo history storage requires cheeseim.mongo.transactions-enabled=true and a replica set; "
                            + "use a replica-set MongoDB deployment (cluster) or explicitly enable transactions for all-in-one/standalone");
        }
        MongoDatabaseFactory factory = providedFactory != null
                ? providedFactory
                : mongoTemplate.getMongoDatabaseFactory();
        if (factory == null) {
            throw new IllegalStateException(
                    "Mongo history storage requires a MongoDatabaseFactory to create replica-set multi-document transactions; "
                            + "configure Spring MongoDB connection settings and use a replica-set deployment");
        }
        TransactionOptions txOptions = TransactionOptions.builder()
                .readConcern(ReadConcern.SNAPSHOT)
                .writeConcern(WriteConcern.MAJORITY)
                .maxCommitTime(5L, TimeUnit.SECONDS)
                .build();
        TransactionTemplate transactionTemplate =
                new TransactionTemplate(new MongoTransactionManager(factory, txOptions));
        transactionTemplate.setTimeout(10);
        return transactionTemplate;
    }

    static boolean resolveTransactionsEnabled(Environment environment) {
        Boolean configured = environment.getProperty("cheeseim.mongo.transactions-enabled", Boolean.class);
        if (configured != null) {
            return configured;
        }
        String runtimeMode = environment.getProperty("cheeseim.runtime.mode");
        if (runtimeMode != null && !runtimeMode.isBlank()) {
            return "cluster".equalsIgnoreCase(runtimeMode);
        }
        return true;
    }

    static long resolveHistoryRetentionMillis(Environment environment) {
        Long retentionDays = environment.getProperty("cheeseim.storage.retention.history-days", Long.class);
        if (retentionDays == null || retentionDays <= 0L) {
            return 0L;
        }
        return TimeUnit.DAYS.toMillis(retentionDays);
    }
}
