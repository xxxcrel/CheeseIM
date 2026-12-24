package com.cheeseocean.im.postdepot.service;

import com.cheeseocean.im.common.api.media.MediaType;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProperties;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProvider;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProviderProperties;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProviderRegistry;
import com.cheeseocean.im.postdepot.config.MediaProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.SmartInitializingSingleton;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 媒体存储 Bucket 启动初始化器。
 *
 * <p>当 {@code cheeseim.media.storage.auto-create-buckets=true} 时，在容器初始化完成后遍历所有已配置的
 * {@code (storageProfile, bucket)} 组合并幂等调用 {@link ObjectStorageProvider#ensureBucketExists(String)}；
 * 默认关闭以符合生产公有云最小权限约束（应用账号通常无建桶 DDL 权限）。</p>
 *
 * @author xxxcrel
 */
@RequiredArgsConstructor
public class MediaBucketInitializer implements SmartInitializingSingleton {

    private static final String DEFAULT_BUCKET_FALLBACK = "cheeseim-media";

    private final ObjectStorageProviderRegistry providerRegistry;
    private final ObjectStorageProperties objectStorageProperties;
    private final MediaProperties mediaProperties;

    @Override
    public void afterSingletonsInstantiated() {
        initializeConfiguredBuckets();
    }

    /**
     * 按当前配置检查并初始化所有已引用的对象存储 Bucket；未开启自动建桶开关时直接跳过。
     */
    public void initializeConfiguredBuckets() {
        if (!mediaProperties.getStorage().isAutoCreateBuckets()) {
            return;
        }
        Set<BucketTarget> targets = resolveConfiguredTargets();
        for (BucketTarget target : targets) {
            ObjectStorageProvider provider = providerRegistry.getProvider(target.profile());
            provider.ensureBucketExists(target.bucket());
        }
        CommonLoggers.POSTDEPOT.info("event=media_buckets_initialized count={}", targets.size());
    }

    Set<BucketTarget> resolveConfiguredTargets() {
        Set<BucketTarget> targets = new LinkedHashSet<>();
        for (Map.Entry<String, ObjectStorageProviderProperties> entry
                : objectStorageProperties.getProviders().entrySet()) {
            String profile = blankToNull(entry.getKey());
            ObjectStorageProviderProperties cfg = entry.getValue();
            if (profile != null && providerRegistry.hasProfile(profile) && cfg != null) {
                String bucket = blankToNull(cfg.getBucket());
                if (bucket != null) {
                    targets.add(new BucketTarget(profile, bucket));
                }
            }
        }
        for (MediaType mediaType : MediaType.values()) {
            String profile = resolveStorageProfile(mediaType);
            if (profile == null || !providerRegistry.hasProfile(profile)) {
                continue;
            }
            String bucket = resolveBucket(mediaType, profile);
            if (bucket != null) {
                targets.add(new BucketTarget(profile, bucket));
            }
        }
        return targets;
    }

    private String resolveStorageProfile(MediaType mediaType) {
        String configured = blankToNull(mediaProperties.getStorage().getProfileByType().get(mediaType));
        return configured != null ? configured : providerRegistry.getDefaultProfile();
    }

    private String resolveBucket(MediaType mediaType, String storageProfile) {
        String explicitBucket = blankToNull(mediaProperties.getStorage().getBucketByType().get(mediaType));
        if (explicitBucket != null) {
            return explicitBucket;
        }
        String dedicatedProfile = blankToNull(mediaProperties.getStorage().getProfileByType().get(mediaType));
        if (dedicatedProfile != null) {
            ObjectStorageProviderProperties dedicatedCfg = objectStorageProperties.getProviders().get(dedicatedProfile);
            if (dedicatedCfg != null && blankToNull(dedicatedCfg.getBucket()) != null) {
                return dedicatedCfg.getBucket().trim();
            }
        }
        if (mediaType == MediaType.AVATAR) {
            String avatarBucket = blankToNull(mediaProperties.getStorage().getAvatarBucket());
            if (avatarBucket != null) {
                return avatarBucket;
            }
        }
        ObjectStorageProviderProperties cfg = objectStorageProperties.getProviders().get(storageProfile);
        if (cfg != null && blankToNull(cfg.getBucket()) != null) {
            return cfg.getBucket().trim();
        }
        return DEFAULT_BUCKET_FALLBACK;
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    record BucketTarget(String profile, String bucket) {
    }
}
