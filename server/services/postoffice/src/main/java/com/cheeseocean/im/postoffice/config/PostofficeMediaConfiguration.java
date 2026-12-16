package com.cheeseocean.im.postoffice.config;

import com.cheeseocean.im.common.core.objectstorage.token.AttachmentTokenProperties;
import com.cheeseocean.im.common.core.objectstorage.token.AttachmentTokenSigner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 网关侧附件发送令牌本地验签器装配（零 RPC 校验，与 {@code media-server} 共享 HS256 密钥）。
 *
 * @author xxxcrel
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AttachmentTokenProperties.class)
public class PostofficeMediaConfiguration {

    @Bean
    @ConditionalOnMissingBean(AttachmentTokenSigner.class)
    public AttachmentTokenSigner postofficeAttachmentTokenSigner(AttachmentTokenProperties properties) {
        return new AttachmentTokenSigner(properties);
    }
}
