package com.cheeseocean.im.common.core.objectstorage;

import com.cheeseocean.im.common.core.objectstorage.model.ObjectStorageHealthStatus;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 对象存储 SPI 注册中心与独立健康探针自动装配。
 *
 * <p>仅当显式启用 {@code cheeseim.object-storage.enabled=true} 时激活，未启用对象存储的服务不受影响。
 * 暴露独立的 {@code objectStorage} Actuator 健康组件，不混入进程 Liveness 探针。</p>
 *
 * @author xxxcrel
 */
@AutoConfiguration(afterName = {
        "com.cheeseocean.im.objectstorage.local.LocalObjectStorageAutoConfiguration",
        "com.cheeseocean.im.objectstorage.s3.S3ObjectStorageAutoConfiguration"
})
@EnableConfigurationProperties(ObjectStorageProperties.class)
@ConditionalOnProperty(prefix = "cheeseim.object-storage", name = "enabled", havingValue = "true")
public class ObjectStorageAutoConfiguration {

    public static final String HEALTH_INDICATOR_BEAN = "objectStorageHealthIndicator";

    @Bean
    @ConditionalOnMissingBean(ObjectStorageProviderRegistry.class)
    public ObjectStorageProviderRegistry objectStorageProviderRegistry(
            ObjectStorageProperties properties,
            List<ObjectStorageProviderFactory> factories) {
        return ObjectStorageProviderRegistry.fromProperties(properties, factories);
    }

    /**
     * 当容器中存在 {@link ObjectStorageHealthProbe} 时注册 {@code objectStorage} 健康指标。
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(HealthIndicator.class)
    @ConditionalOnBean(ObjectStorageHealthProbe.class)
    static class ObjectStorageHealthIndicatorConfiguration {

        @Bean(name = HEALTH_INDICATOR_BEAN)
        @ConditionalOnMissingBean(name = HEALTH_INDICATOR_BEAN)
        public HealthIndicator objectStorageHealthIndicator(ObjectStorageHealthProbe probe) {
            return () -> aggregate(probe);
        }
    }

    static Health aggregate(ObjectStorageHealthProbe probe) {
        Map<String, ObjectStorageHealthStatus> statuses = probe.checkAll();
        if (statuses == null || statuses.isEmpty()) {
            return Health.unknown().withDetail("reason", "No active object storage profiles").build();
        }
        boolean allHealthy = true;
        Map<String, Object> details = new LinkedHashMap<>();
        for (Map.Entry<String, ObjectStorageHealthStatus> entry : statuses.entrySet()) {
            ObjectStorageHealthStatus status = entry.getValue();
            if (status == null) {
                continue;
            }
            if (!status.healthy()) {
                allHealthy = false;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("status", status.healthy() ? "UP" : "DOWN");
            item.put("provider", status.providerId());
            item.put("detail", status.detail());
            if (status.checkedAt() != null) {
                item.put("checkedAt", status.checkedAt().toString());
            }
            details.put(entry.getKey(), item);
        }
        Health.Builder builder = allHealthy ? Health.up() : Health.down();
        details.forEach(builder::withDetail);
        return builder.build();
    }
}
