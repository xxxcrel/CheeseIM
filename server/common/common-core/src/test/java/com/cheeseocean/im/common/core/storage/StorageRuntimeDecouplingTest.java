package com.cheeseocean.im.common.core.storage;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证零 MongoDB 自动装配过滤与统一存储健康探针聚合行为。
 *
 * @author xxxcrel
 */
class StorageRuntimeDecouplingTest {

    @Test
    void mongoFilterShouldSuppressAllMongoAutoConfigsOnlyWhenNoDomainUsesMongo() {
        String[] candidates = new String[]{
                "org.springframework.boot.mongodb.autoconfigure.MongoAutoConfiguration",
                "org.springframework.boot.mongodb.autoconfigure.health.MongoHealthContributorAutoConfiguration",
                "org.springframework.boot.data.mongodb.autoconfigure.DataMongoAutoConfiguration",
                "org.springframework.boot.data.mongodb.autoconfigure.DataMongoRepositoriesAutoConfiguration",
                "com.cheeseocean.im.storage.postgres.BusinessPostgresAutoConfiguration"
        };

        // 默认 mongo 模式：全部放行。
        assertThat(runFilter(new MockEnvironment(), candidates))
                .containsExactly(true, true, true, true, true);

        // 纯 PostgreSQL 模式：过滤全部 Mongo 自动配置，保留非 Mongo 配置。
        MockEnvironment purePg = new MockEnvironment().withProperty("cheeseim.storage.type", "postgres");
        assertThat(StorageEngineType.isAnyDomainUsing(purePg, StorageEngineType.MONGO)).isFalse();
        assertThat(runFilter(purePg, candidates))
                .containsExactly(false, false, false, false, true);

        // 纯 MySQL 模式：过滤全部 Mongo 自动配置。
        MockEnvironment pureMysql = new MockEnvironment().withProperty("cheeseim.storage.type", "mysql");
        assertThat(StorageEngineType.isAnyDomainUsing(pureMysql, StorageEngineType.MONGO)).isFalse();
        assertThat(runFilter(pureMysql, candidates))
                .containsExactly(false, false, false, false, true);

        // 混合模式（业务 Mongo + 历史 PG）：仍需保留 Mongo 自动配置。
        MockEnvironment hybridMongoBiz = new MockEnvironment()
                .withProperty("cheeseim.storage.type", "mongo")
                .withProperty("cheeseim.storage.history.type", "postgres");
        assertThat(StorageEngineType.isAnyDomainUsing(hybridMongoBiz, StorageEngineType.MONGO)).isTrue();
        assertThat(runFilter(hybridMongoBiz, candidates))
                .containsExactly(true, true, true, true, true);

        // 混合模式（业务 PG + 历史 Mongo）：仍需保留 Mongo 自动配置。
        MockEnvironment hybridMongoHistory = new MockEnvironment()
                .withProperty("cheeseim.storage.type", "postgres")
                .withProperty("cheeseim.storage.history.type", "mongo");
        assertThat(StorageEngineType.isAnyDomainUsing(hybridMongoHistory, StorageEngineType.MONGO)).isTrue();
        assertThat(runFilter(hybridMongoHistory, candidates))
                .containsExactly(true, true, true, true, true);
    }

    @Test
    void storageHealthAutoConfigurationShouldBackOffWithoutProbesAndAggregateActiveProbes() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(StorageHealthAutoConfiguration.class));

        // 无 StorageHealthProbe 时不注册（如 api-server / postoffice）。
        runner.run(context -> assertThat(context)
                .doesNotHaveBean(StorageHealthAutoConfiguration.HEALTH_INDICATOR_BEAN));

        // 全部激活探针 UP 时聚合为 UP。
        runner
                .withBean("bizProbe", StorageHealthProbe.class,
                        () -> () -> StorageHealthStatus.up("business:postgres", StorageEngineType.POSTGRES))
                .withBean("histProbe", StorageHealthProbe.class,
                        () -> () -> StorageHealthStatus.up("history:postgres", StorageEngineType.POSTGRES))
                .run(context -> {
                    HealthIndicator indicator = context.getBean(
                            StorageHealthAutoConfiguration.HEALTH_INDICATOR_BEAN, HealthIndicator.class);
                    Health health = indicator.health();
                    assertThat(health.getStatus()).isEqualTo(Status.UP);
                    assertThat(health.getDetails()).containsKeys("business:postgres", "history:postgres");
                });

        // 任意激活探针 DOWN 或抛异常时聚合为 DOWN。
        runner
                .withBean("bizProbe", StorageHealthProbe.class,
                        () -> () -> StorageHealthStatus.up("business:mongo", StorageEngineType.MONGO))
                .withBean("histProbe", StorageHealthProbe.class,
                        () -> () -> StorageHealthStatus.down("history:postgres", StorageEngineType.POSTGRES, "connection refused"))
                .run(context -> {
                    HealthIndicator indicator = context.getBean(
                            StorageHealthAutoConfiguration.HEALTH_INDICATOR_BEAN, HealthIndicator.class);
                    Health health = indicator.health();
                    assertThat(health.getStatus()).isEqualTo(Status.DOWN);
                    assertThat(health.getDetails()).containsKeys("business:mongo", "history:postgres");
                });
    }

    private static boolean[] runFilter(MockEnvironment environment, String[] candidates) {
        StorageMongoAutoConfigurationFilter filter = new StorageMongoAutoConfigurationFilter();
        filter.setEnvironment(environment);
        return filter.match(candidates, null);
    }
}
