package com.cheeseocean.im.infra.state.config;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.util.StringUtils;

/**
 * Redis 运行条件。
 *
 * @author xxxcrel
 */
public final class RedisConfigurationConditions {

    private RedisConfigurationConditions() {
    }

    public static boolean isRedisConfigured(Environment environment) {
        return isClusterRedisEndpointConfigured(environment)
                || hasText(environment, "spring.data.redis.port")
                || hasText(environment, "spring.data.redis.database");
    }

    /**
     * 集群模式强守卫仅认显式远端连接地址，避免默认 {@code spring.data.redis.database=0} 掩盖漏配。
     */
    public static boolean isClusterRedisEndpointConfigured(Environment environment) {
        return hasText(environment, "spring.redis.host")
                || hasText(environment, "spring.data.redis.host")
                || hasText(environment, "spring.data.redis.url")
                || hasText(environment, "spring.data.redis.sentinel.nodes")
                || hasText(environment, "spring.data.redis.cluster.nodes");
    }

    public static final class RedisConfigured implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return isRedisConfigured(context.getEnvironment());
        }
    }

    public static final class ClusterModeWithoutRedis implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            Environment environment = context.getEnvironment();
            return "cluster".equalsIgnoreCase(environment.getProperty("cheeseim.runtime.mode"))
                    && !isClusterRedisEndpointConfigured(environment);
        }
    }

    private static boolean hasText(Environment environment, String key) {
        return StringUtils.hasText(environment.getProperty(key));
    }
}
