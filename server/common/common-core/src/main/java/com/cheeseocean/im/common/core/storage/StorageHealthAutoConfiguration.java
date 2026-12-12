package com.cheeseocean.im.common.core.storage;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Bean;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 统一存储健康探针自动装配，向 Actuator 暴露 {@code storage} 健康组件供 {@code readiness} 探针检查。
 *
 * <p>仅当容器存在至少一个激活的 {@link StorageHealthProbe} 且 classpath 存在 Actuator Health API 时生效，
 * 无持久化层的服务（如 {@code api-server}、{@code postoffice}）与无 Actuator 的 {@code ops-cli} 均不受影响。</p>
 *
 * @author xxxcrel
 */
@AutoConfiguration(afterName = {
        "com.cheeseocean.im.storage.business.mongo.config.CommonMongoPersistenceConfiguration",
        "com.cheeseocean.im.storage.history.mongo.HistoryMongoAutoConfiguration",
        "com.cheeseocean.im.storage.postgres.BusinessPostgresAutoConfiguration",
        "com.cheeseocean.im.storage.postgres.HistoryPostgresAutoConfiguration",
        "com.cheeseocean.im.storage.mysql.BusinessMysqlAutoConfiguration",
        "com.cheeseocean.im.storage.mysql.HistoryMysqlAutoConfiguration"
})
@ConditionalOnClass(HealthIndicator.class)
@ConditionalOnBean(StorageHealthProbe.class)
public class StorageHealthAutoConfiguration {

    public static final String HEALTH_INDICATOR_BEAN = "storageHealthIndicator";

    @Bean(name = HEALTH_INDICATOR_BEAN)
    @ConditionalOnMissingBean(name = HEALTH_INDICATOR_BEAN)
    public HealthIndicator storageHealthIndicator(List<StorageHealthProbe> probes) {
        return () -> aggregate(probes);
    }

    static Health aggregate(List<StorageHealthProbe> probes) {
        if (probes == null || probes.isEmpty()) {
            return Health.unknown().withDetail("reason", "No active storage probes").build();
        }
        boolean allUp = true;
        Map<String, Object> details = new LinkedHashMap<>();
        for (StorageHealthProbe probe : probes) {
            if (probe == null) {
                continue;
            }
            StorageHealthStatus status;
            try {
                status = probe.check();
            } catch (RuntimeException ex) {
                status = new StorageHealthStatus(
                        probe.getClass().getSimpleName(),
                        null,
                        false,
                        ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
            }
            if (status == null) {
                continue;
            }
            if (!status.up()) {
                allUp = false;
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("status", status.up() ? "UP" : "DOWN");
            if (status.engine() != null) {
                entry.put("engine", status.engine().getCode());
            }
            entry.put("detail", status.detail());
            details.put(status.component(), entry);
        }
        Health.Builder builder = allUp ? Health.up() : Health.down();
        details.forEach(builder::withDetail);
        return builder.build();
    }
}
