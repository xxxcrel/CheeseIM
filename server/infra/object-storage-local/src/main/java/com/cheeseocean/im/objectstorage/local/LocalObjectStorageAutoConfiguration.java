package com.cheeseocean.im.objectstorage.local;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

/**
 * 本地开发对象存储工厂自动装配，向 {@code ObjectStorageProviderRegistry} 提供 {@code local} 实现。
 *
 * @author xxxcrel
 */
@AutoConfiguration
public class LocalObjectStorageAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(LocalObjectStorageProviderFactory.class)
    public LocalObjectStorageProviderFactory localObjectStorageProviderFactory(
            ObjectProvider<ObjectMapper> objectMapperProvider) {
        return new LocalObjectStorageProviderFactory(objectMapperProvider.getIfAvailable(ObjectMapper::new));
    }
}
