package com.cheeseocean.im.apiserver.config;

import com.cheeseocean.im.common.core.util.ObjectMapperFactory;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * API 入口专属基础设施装配。
 *
 * <p>只提供共享 Jackson 2 ObjectMapper；Redis 幂等状态存储由 {@code infra-state}
 * 经 {@code IdempotencyStoreAutoConfiguration} 按 port 自动装配。</p>
 *
 * @author xxxcrel
 */
@Configuration(proxyBeanMethods = false)
public class ApiServerInfrastructureConfiguration {

    @Bean
    @ConditionalOnMissingBean(ObjectMapper.class)
    public ObjectMapper apiObjectMapper() {
        return ObjectMapperFactory.createDefaultMapper();
    }
}
