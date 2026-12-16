package com.cheeseocean.im.objectstorage.s3;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

/**
 * S3 兼容对象存储工厂自动装配，向 {@code ObjectStorageProviderRegistry} 提供 {@code s3} 实现。
 *
 * @author xxxcrel
 */
@AutoConfiguration
public class S3ObjectStorageAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(S3ObjectStorageProviderFactory.class)
    public S3ObjectStorageProviderFactory s3ObjectStorageProviderFactory() {
        return new S3ObjectStorageProviderFactory();
    }
}
