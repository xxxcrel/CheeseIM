package com.cheeseocean.im.storage.history.mongo;

import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.storage.ConditionalOnStorageEngine;
import com.cheeseocean.im.common.core.storage.StorageDomain;
import com.cheeseocean.im.common.core.storage.StorageEngineType;
import com.cheeseocean.im.common.core.storage.StorageHealthProbe;
import com.cheeseocean.im.common.core.storage.StorageHealthStatus;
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
 * 历史 Mongo adapter 的唯一装配入口。
 *
 * <p>默认启用（{@code cheeseim.storage.history.type=mongo} 或未配置），只有显式依赖 storage-history 且已有 MongoTemplate 的进程才会获得该实现。</p>
 *
 * @author xxxcrel
 */
@AutoConfiguration(after = {MongoAutoConfiguration.class, DataMongoAutoConfiguration.class})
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
    @ConditionalOnMissingBean(name = "mongoHistoryStorageHealthProbe")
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
                        ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
            }
        };
    }
}
