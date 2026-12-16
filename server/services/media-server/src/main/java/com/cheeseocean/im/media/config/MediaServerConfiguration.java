package com.cheeseocean.im.media.config;

import com.cheeseocean.im.common.api.media.MediaType;
import com.cheeseocean.im.common.core.business.model.MediaObject;
import com.cheeseocean.im.common.core.business.repository.MediaRepository;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProviderRegistry;
import com.cheeseocean.im.common.core.objectstorage.token.AttachmentTokenProperties;
import com.cheeseocean.im.common.core.objectstorage.token.AttachmentTokenSigner;
import com.cheeseocean.im.media.service.MagicBytesDetector;
import com.cheeseocean.im.media.service.MediaAccessAuthorizer;
import com.cheeseocean.im.media.service.MediaOrphanCleanupService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code media-server} 领域组件与默认扩展点装配。
 *
 * <p>仅当容器已激活 {@link ObjectStorageProviderRegistry} 时装配 {@link MediaServiceImpl} 与清理器，
 * 避免未开启对象存储的 {@code bootstrap-all} 联调环境受影响。</p>
 *
 * @author xxxcrel
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({MediaProperties.class, AttachmentTokenProperties.class})
public class MediaServerConfiguration {

    @Bean
    @ConditionalOnMissingBean(MagicBytesDetector.class)
    public MagicBytesDetector magicBytesDetector() {
        return new MagicBytesDetector();
    }

    @Bean
    @ConditionalOnMissingBean(AttachmentTokenSigner.class)
    public AttachmentTokenSigner attachmentTokenSigner(AttachmentTokenProperties properties) {
        return new AttachmentTokenSigner(properties);
    }

    @Bean
    @ConditionalOnMissingBean(MediaAccessAuthorizer.class)
    public MediaAccessAuthorizer defaultMediaAccessAuthorizer() {
        return (tenantId, requesterUserId, mediaObjects) -> {
            Map<String, Boolean> decisions = new LinkedHashMap<>();
            for (MediaObject obj : mediaObjects) {
                boolean allowed = obj.getMediaType() == MediaType.AVATAR
                        || (requesterUserId != null && requesterUserId.equals(obj.getOwnerId()));
                decisions.put(obj.getMediaId(), allowed);
            }
            return decisions;
        };
    }

    @Bean
    @ConditionalOnProperty(prefix = "cheeseim.object-storage", name = "enabled", havingValue = "true")
    @ConditionalOnMissingBean(MediaOrphanCleanupService.class)
    public MediaOrphanCleanupService mediaOrphanCleanupService(
            MediaRepository mediaRepository,
            ObjectStorageProviderRegistry providerRegistry,
            MediaProperties mediaProperties) {
        return new MediaOrphanCleanupService(mediaRepository, providerRegistry, mediaProperties);
    }
}
