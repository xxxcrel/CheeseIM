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
 * 验证统一存储健康探针聚合与存储域开关语义。
 *
 * @author xxxcrel
 */
class StorageRuntimeDecouplingTest {

    @Test
    void isAnyDomainUsingShouldRespectEnabledDomainsAndEngine() {
        MockEnvironment statelessService = new MockEnvironment()
                .withProperty(StorageDomain.ENABLED_DOMAINS_PROPERTY, "none");
        assertThat(StorageEngineType.isAnyDomainUsing(statelessService, StorageEngineType.POSTGRES)).isFalse();

        MockEnvironment purePg = new MockEnvironment()
                .withProperty(StorageDomain.ENABLED_DOMAINS_PROPERTY, "business,history")
                .withProperty("cheeseim.storage.type", "postgres");
        assertThat(StorageEngineType.isAnyDomainUsing(purePg, StorageEngineType.POSTGRES)).isTrue();
    }

    @Test
    void storageHealthAutoConfigurationShouldBackOffWithoutProbesAndAggregateActiveProbes() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(StorageHealthAutoConfiguration.class));

        // 无 StorageHealthProbe 时不注册（如 postdesk / postoffice）。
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
                        () -> () -> StorageHealthStatus.up("business:postgres", StorageEngineType.POSTGRES))
                .withBean("histProbe", StorageHealthProbe.class,
                        () -> () -> StorageHealthStatus.down("history:postgres", StorageEngineType.POSTGRES, "connection refused"))
                .run(context -> {
                    HealthIndicator indicator = context.getBean(
                            StorageHealthAutoConfiguration.HEALTH_INDICATOR_BEAN, HealthIndicator.class);
                    Health health = indicator.health();
                    assertThat(health.getStatus()).isEqualTo(Status.DOWN);
                    assertThat(health.getDetails()).containsKeys("business:postgres", "history:postgres");
                });
    }
}
