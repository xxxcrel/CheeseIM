package com.cheeseocean.im.postdepot.config;

import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.api.permission.ConversationPermissionService;
import com.cheeseocean.im.common.core.business.repository.MediaRepository;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProperties;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProviderRegistry;
import com.cheeseocean.im.common.core.objectstorage.token.AttachmentTokenProperties;
import com.cheeseocean.im.common.core.objectstorage.token.AttachmentTokenSigner;
import com.cheeseocean.im.common.core.store.lock.DistributedLeaseLock;
import com.cheeseocean.im.postdepot.service.ImConversationMediaAccessAuthorizer;
import com.cheeseocean.im.postdepot.service.ImageThumbnailGenerator;
import com.cheeseocean.im.postdepot.service.MagicBytesDetector;
import com.cheeseocean.im.postdepot.service.MediaAccessAuthorizer;
import com.cheeseocean.im.postdepot.service.MediaBackgroundScheduler;
import com.cheeseocean.im.postdepot.service.MediaBucketInitializer;
import com.cheeseocean.im.postdepot.service.MediaOrphanCleanupService;
import com.cheeseocean.im.postdepot.service.MediaReconciliationService;
import com.cheeseocean.im.postdepot.service.MediaTaskWorkerService;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.spring.ReferenceBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * {@code postdepot} 领域组件与默认扩展点装配。
 *
 * <p>默认装配 {@link ImConversationMediaAccessAuthorizer} 作为 {@link MediaAccessAuthorizer} 实现；
 * 仅当配置 {@code cheeseim.object-storage.enabled=true} 时装配 Dubbo 下游引用、存储初始化器、
 * 异步任务 Worker、对账器与清理器，避免未开启对象存储的环境受影响。</p>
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
    @ConditionalOnMissingBean(MessageHistoryQueryService.class)
    @ConditionalOnProperty(prefix = "cheeseim.object-storage", name = "enabled", havingValue = "true")
    @DubboReference(check = false, retries = 0, actives = 100)
    public ReferenceBean<MessageHistoryQueryService> mediaHistoryQueryServiceReference() {
        return new ReferenceBean<>();
    }

    @Bean
    @ConditionalOnMissingBean(ConversationPermissionService.class)
    @ConditionalOnProperty(prefix = "cheeseim.object-storage", name = "enabled", havingValue = "true")
    @DubboReference(check = false, retries = 0, actives = 100)
    public ReferenceBean<ConversationPermissionService> mediaConversationPermissionServiceReference() {
        return new ReferenceBean<>();
    }

    @Bean
    @ConditionalOnMissingBean(MediaAccessAuthorizer.class)
    public MediaAccessAuthorizer mediaAccessAuthorizer(
            ObjectProvider<MessageHistoryQueryService> historyQueryServiceProvider,
            ObjectProvider<ConversationPermissionService> conversationPermissionServiceProvider,
            MediaProperties mediaProperties) {
        return new ImConversationMediaAccessAuthorizer(
                firstOrNull(historyQueryServiceProvider),
                firstOrNull(conversationPermissionServiceProvider),
                mediaProperties);
    }

    @Bean
    @ConditionalOnProperty(prefix = "cheeseim.object-storage", name = "enabled", havingValue = "true")
    @ConditionalOnMissingBean(MediaBucketInitializer.class)
    public MediaBucketInitializer mediaBucketInitializer(
            ObjectStorageProviderRegistry providerRegistry,
            ObjectStorageProperties objectStorageProperties,
            MediaProperties mediaProperties) {
        return new MediaBucketInitializer(providerRegistry, objectStorageProperties, mediaProperties);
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

    @Bean
    @ConditionalOnMissingBean(ImageThumbnailGenerator.class)
    public ImageThumbnailGenerator imageThumbnailGenerator() {
        return new ImageThumbnailGenerator();
    }

    @Bean
    @ConditionalOnProperty(prefix = "cheeseim.object-storage", name = "enabled", havingValue = "true")
    @ConditionalOnMissingBean(MediaTaskWorkerService.class)
    public MediaTaskWorkerService mediaTaskWorkerService(
            MediaRepository mediaRepository,
            ObjectStorageProviderRegistry providerRegistry,
            MediaProperties mediaProperties,
            ImageThumbnailGenerator imageThumbnailGenerator,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        return new MediaTaskWorkerService(
                mediaRepository,
                providerRegistry,
                mediaProperties,
                imageThumbnailGenerator,
                firstOrNull(meterRegistryProvider));
    }

    @Bean
    @ConditionalOnProperty(prefix = "cheeseim.object-storage", name = "enabled", havingValue = "true")
    @ConditionalOnMissingBean(MediaReconciliationService.class)
    public MediaReconciliationService mediaReconciliationService(
            MediaRepository mediaRepository,
            ObjectStorageProviderRegistry providerRegistry,
            ObjectProvider<MessageHistoryQueryService> historyQueryServiceProvider,
            MediaProperties mediaProperties,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        return new MediaReconciliationService(
                mediaRepository,
                providerRegistry,
                firstOrNull(historyQueryServiceProvider),
                mediaProperties,
                firstOrNull(meterRegistryProvider));
    }

    @Bean
    @ConditionalOnProperty(prefix = "cheeseim.object-storage", name = "enabled", havingValue = "true")
    @ConditionalOnMissingBean(MediaBackgroundScheduler.class)
    public MediaBackgroundScheduler mediaBackgroundScheduler(
            MediaTaskWorkerService taskWorkerService,
            MediaOrphanCleanupService orphanCleanupService,
            MediaReconciliationService reconciliationService,
            MediaProperties mediaProperties,
            ObjectProvider<DistributedLeaseLock> distributedLeaseLockProvider) {
        return new MediaBackgroundScheduler(
                taskWorkerService,
                orphanCleanupService,
                reconciliationService,
                mediaProperties,
                firstOrNull(distributedLeaseLockProvider));
    }

    private static <T> T firstOrNull(ObjectProvider<T> provider) {
        return provider == null ? null : provider.orderedStream().findFirst().orElse(null);
    }
}
