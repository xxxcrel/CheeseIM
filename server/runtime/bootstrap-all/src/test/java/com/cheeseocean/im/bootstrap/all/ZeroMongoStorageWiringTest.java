package com.cheeseocean.im.bootstrap.all;

import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.business.repository.UserRepository;
import com.cheeseocean.im.common.core.business.transaction.PersistenceTransactionExecutor;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.queue.dlt.DltRedriveAuditStore;
import com.cheeseocean.im.common.core.storage.StorageHealthAutoConfiguration;
import com.cheeseocean.im.common.core.store.fanout.GroupFanoutJobStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 在包含全量 runtimeOnly 适配器（Mongo + PostgreSQL + MySQL）的真实类路径上，
 * 验证纯 PostgreSQL / 纯 MySQL 模式能够零 MongoDB 启动并通过统一 {@code storage} 就绪探针。
 *
 * @author xxxcrel
 */
class ZeroMongoStorageWiringTest {

    /**
     * 仅排除与存储无关的 Web/Redis/Kafka/Dubbo 自动装配，刻意不排除任何 Spring Boot Mongo 自动装配，
     * 以真实触发 {@code META-INF/spring.factories} 中的 {@code StorageMongoAutoConfigurationFilter}。
     */
    private static final String UNRELATED_EXCLUDES = String.join(",",
            "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration",
            "org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration",
            "org.springframework.boot.data.redis.autoconfigure.DataRedisRepositoriesAutoConfiguration",
            "org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration",
            "org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration",
            "org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration",
            "org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration",
            "org.apache.dubbo.spring.boot.autoconfigure.DubboAutoConfiguration",
            "org.apache.dubbo.spring.boot.autoconfigure.DubboRelaxedBinding2AutoConfiguration",
            "com.cheeseocean.im.infra.state.config.StateStoreAutoConfigurer",
            "com.cheeseocean.im.infra.state.config.IdempotencyStoreAutoConfiguration",
            "com.cheeseocean.im.infra.state.config.ImTokenAuthAutoConfiguration",
            "com.cheeseocean.im.infra.state.cache.config.CacheAutoConfigurer",
            "com.cheeseocean.im.infra.state.sequence.ConversationSeqAllocatorConfigurer",
            "com.cheeseocean.im.infra.queue.kafka.KafkaQueueConfiguration",
            "com.cheeseocean.im.infra.queue.kafka.KafkaTopicConfiguration",
            "com.cheeseocean.im.infra.queue.config.QueueInfrastructureAutoConfiguration"
    );

    @Configuration
    @EnableAutoConfiguration
    static class StorageAutoConfigApp {
    }

    @Test
    void purePostgresShouldBootWithoutMongoAndPassStorageReadinessHealthCheck() {
        String dbName = "zero_mongo_pg_" + UUID.randomUUID().toString().replace("-", "");
        new ApplicationContextRunner()
                .withUserConfiguration(StorageAutoConfigApp.class)
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withPropertyValues(
                        "spring.autoconfigure.exclude=" + UNRELATED_EXCLUDES,
                        "management.endpoint.health.probes.enabled=true",
                        "management.endpoint.health.group.readiness.include=readinessState,storage",
                        "cheeseim.runtime.mode=cluster",
                        "cheeseim.storage.type=postgres",
                        "cheeseim.storage.postgres.url=jdbc:h2:mem:" + dbName
                                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
                        "cheeseim.storage.postgres.driver-class-name=org.h2.Driver",
                        "cheeseim.storage.postgres.username=sa",
                        "cheeseim.storage.postgres.password=",
                        "cheeseim.storage.postgres.schema-init-enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertZeroMongoBeans(context);
                    assertAllJdbcStorageBeansActive(context);

                    HealthIndicator indicator = context.getBean(
                            StorageHealthAutoConfiguration.HEALTH_INDICATOR_BEAN, HealthIndicator.class);
                    Health health = indicator.health();
                    assertThat(health.getStatus()).isEqualTo(Status.UP);
                    // 同池复用时历史域不再重复注册探针，仅保留单一 business:postgres 探活。
                    assertThat(health.getDetails()).containsOnlyKeys("business:postgres");
                });
    }

    @Test
    void purePostgresWithDedicatedHistoryUrlShouldExposeBothStorageProbes() {
        String bizDb = "zero_mongo_pg_biz_" + UUID.randomUUID().toString().replace("-", "");
        String histDb = "zero_mongo_pg_hist_" + UUID.randomUUID().toString().replace("-", "");
        new ApplicationContextRunner()
                .withUserConfiguration(StorageAutoConfigApp.class)
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withPropertyValues(
                        "spring.autoconfigure.exclude=" + UNRELATED_EXCLUDES,
                        "management.endpoint.health.probes.enabled=true",
                        "management.endpoint.health.group.readiness.include=readinessState,storage",
                        "cheeseim.runtime.mode=cluster",
                        "cheeseim.storage.type=postgres",
                        "cheeseim.storage.enabled-domains=business,history",
                        "cheeseim.storage.postgres.url=jdbc:h2:mem:" + bizDb
                                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
                        "cheeseim.storage.postgres.history.url=jdbc:h2:mem:" + histDb
                                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
                        "cheeseim.storage.postgres.driver-class-name=org.h2.Driver",
                        "cheeseim.storage.postgres.username=sa",
                        "cheeseim.storage.postgres.password=",
                        "cheeseim.storage.postgres.schema-init-enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertZeroMongoBeans(context);
                    HealthIndicator indicator = context.getBean(
                            StorageHealthAutoConfiguration.HEALTH_INDICATOR_BEAN, HealthIndicator.class);
                    Health health = indicator.health();
                    assertThat(health.getStatus()).isEqualTo(Status.UP);
                    assertThat(health.getDetails()).containsOnlyKeys("business:postgres", "history:postgres");
                });
    }

    @Test
    void pureMysqlShouldBootWithoutMongoAndPassStorageReadinessHealthCheck() {
        String dbName = "zero_mongo_mysql_" + UUID.randomUUID().toString().replace("-", "");
        new ApplicationContextRunner()
                .withUserConfiguration(StorageAutoConfigApp.class)
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withPropertyValues(
                        "spring.autoconfigure.exclude=" + UNRELATED_EXCLUDES,
                        "management.endpoint.health.probes.enabled=true",
                        "management.endpoint.health.group.readiness.include=readinessState,storage",
                        "cheeseim.runtime.mode=cluster",
                        "cheeseim.storage.type=mysql",
                        "cheeseim.storage.mysql.url=jdbc:h2:mem:" + dbName
                                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
                        "cheeseim.storage.mysql.driver-class-name=org.h2.Driver",
                        "cheeseim.storage.mysql.username=sa",
                        "cheeseim.storage.mysql.password=",
                        "cheeseim.storage.mysql.schema-init-enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertZeroMongoBeans(context);
                    assertAllJdbcStorageBeansActive(context);

                    HealthIndicator indicator = context.getBean(
                            StorageHealthAutoConfiguration.HEALTH_INDICATOR_BEAN, HealthIndicator.class);
                    Health health = indicator.health();
                    assertThat(health.getStatus()).isEqualTo(Status.UP);
                    assertThat(health.getDetails()).containsOnlyKeys("business:mysql");
                });
    }

    private static void assertZeroMongoBeans(
            org.springframework.boot.test.context.assertj.AssertableApplicationContext context) {
        assertThat(context.getBeanDefinitionNames())
                .filteredOn(name -> !name.startsWith("zeroMongoStorageWiringTest."))
                .noneMatch(name -> name.toLowerCase().contains("mongo"));
    }

    private static void assertAllJdbcStorageBeansActive(
            org.springframework.boot.test.context.assertj.AssertableApplicationContext context) {
        assertThat(context).hasSingleBean(PersistenceTransactionExecutor.class);
        assertThat(context.getBean(PersistenceTransactionExecutor.class).isTransactionsEnabled()).isTrue();
        assertThat(context).hasSingleBean(UserRepository.class);
        assertThat(context).hasSingleBean(GroupMemberEpochRepository.class);
        assertThat(context).hasSingleBean(UserConversationSyncPointRepository.class);
        assertThat(context).hasSingleBean(GroupFanoutJobStore.class);
        assertThat(context).hasSingleBean(ConversationControlEventRepository.class);
        assertThat(context).hasSingleBean(DltRedriveAuditStore.class);
        assertThat(context).hasSingleBean(MessageHistoryRepository.class);

        assertThat(context.getBean(UserRepository.class).countAll()).isZero();
        assertThat(context.getBean(MessageHistoryRepository.class)
                .findRecentMessages("s:u1:u2", 10)).isEmpty();
    }
}
