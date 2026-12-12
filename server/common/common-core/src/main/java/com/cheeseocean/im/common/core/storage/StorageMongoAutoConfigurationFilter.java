package com.cheeseocean.im.common.core.storage;

import org.springframework.boot.autoconfigure.AutoConfigurationImportFilter;
import org.springframework.boot.autoconfigure.AutoConfigurationMetadata;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;

import java.util.Set;

/**
 * 零 MongoDB 运行时自动装配过滤器。
 *
 * <p>当业务域与历史域均未选择 {@link StorageEngineType#MONGO} 时，直接过滤掉 Spring Boot 4 的
 * MongoDB 客户端、Spring Data MongoDB、健康探针与指标自动装配，确保纯 PostgreSQL / MySQL 模式下
 * 即使 classpath 存在 {@code spring-boot-starter-data-mongodb} 也不会初始化 MongoClient 或探测 27017。</p>
 *
 * @author xxxcrel
 */
public class StorageMongoAutoConfigurationFilter implements AutoConfigurationImportFilter, EnvironmentAware {

    static final Set<String> MONGO_AUTO_CONFIGURATIONS = Set.of(
            "org.springframework.boot.mongodb.autoconfigure.MongoAutoConfiguration",
            "org.springframework.boot.mongodb.autoconfigure.MongoReactiveAutoConfiguration",
            "org.springframework.boot.mongodb.autoconfigure.health.MongoHealthContributorAutoConfiguration",
            "org.springframework.boot.mongodb.autoconfigure.health.MongoReactiveHealthContributorAutoConfiguration",
            "org.springframework.boot.mongodb.autoconfigure.metrics.MongoMetricsAutoConfiguration",
            "org.springframework.boot.data.mongodb.autoconfigure.DataMongoAutoConfiguration",
            "org.springframework.boot.data.mongodb.autoconfigure.DataMongoReactiveAutoConfiguration",
            "org.springframework.boot.data.mongodb.autoconfigure.DataMongoRepositoriesAutoConfiguration",
            "org.springframework.boot.data.mongodb.autoconfigure.DataMongoReactiveRepositoriesAutoConfiguration"
    );

    private Environment environment;

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    @Override
    public boolean[] match(String[] autoConfigurationClasses, AutoConfigurationMetadata autoConfigurationMetadata) {
        boolean mongoActive = StorageEngineType.isAnyDomainUsing(environment, StorageEngineType.MONGO);
        boolean[] matches = new boolean[autoConfigurationClasses.length];
        for (int i = 0; i < autoConfigurationClasses.length; i++) {
            String candidate = autoConfigurationClasses[i];
            matches[i] = mongoActive || candidate == null || !MONGO_AUTO_CONFIGURATIONS.contains(candidate);
        }
        return matches;
    }
}
