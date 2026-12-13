package com.cheeseocean.im.storage.mongo.history;

import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.storage.ConditionalOnStorageEngine;
import com.cheeseocean.im.common.core.storage.StorageDomain;
import com.cheeseocean.im.common.core.storage.StorageEngineType;
import com.cheeseocean.im.common.core.storage.StorageHealthProbe;
import com.cheeseocean.im.common.core.storage.StorageHealthStatus;
import com.cheeseocean.im.storage.mongo.business.config.BusinessMongoAutoConfiguration;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.data.mongodb.autoconfigure.DataMongoAutoConfiguration;
import org.springframework.boot.mongodb.autoconfigure.MongoAutoConfiguration;
import org.springframework.core.env.Environment;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.context.annotation.Bean;

/**
 * 历史域 Mongo 持久化适配器自动装配入口。
 *
 * <p>受 {@code cheeseim.storage.enabled-domains} 包含 {@code history} 且当前引擎为 {@code mongo} 双重门控；
 * 同进程已注册业务域 Mongo 探针时不再重复注册同连接健康探针。</p>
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
            ObjectMapper objectMapper) {
        return new MongoMessageHistoryRepository(mongoTemplate, objectMapper);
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
}
