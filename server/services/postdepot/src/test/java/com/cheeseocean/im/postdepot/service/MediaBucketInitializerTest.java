package com.cheeseocean.im.postdepot.service;

import com.cheeseocean.im.common.api.media.MediaType;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageCapabilities;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProperties;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProvider;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProviderProperties;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProviderRegistry;
import com.cheeseocean.im.postdepot.config.MediaProperties;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link MediaBucketInitializer} 单元测试：覆盖默认关闭、去重初始化默认/头像/类型覆盖 Bucket。
 *
 * @author xxxcrel
 */
class MediaBucketInitializerTest {

    @Test
    void shouldSkipBucketInitializationWhenDisabledByDefault() {
        ObjectStorageProvider primary = mockProvider();
        ObjectStorageProviderRegistry registry = new ObjectStorageProviderRegistry(
                "primary", Map.of("primary", primary));
        ObjectStorageProperties storageProps = buildStorageProperties("cheeseim-media", null);
        MediaProperties mediaProps = new MediaProperties();

        MediaBucketInitializer initializer = new MediaBucketInitializer(registry, storageProps, mediaProps);
        initializer.afterSingletonsInstantiated();

        verify(primary, never()).ensureBucketExists(anyString());
    }

    @Test
    void shouldEnsureAllConfiguredBucketsDeduplicatedWhenEnabled() {
        ObjectStorageProvider primary = mockProvider();
        ObjectStorageProvider archive = mockProvider();
        Map<String, ObjectStorageProvider> providers = new LinkedHashMap<>();
        providers.put("primary", primary);
        providers.put("archive", archive);
        ObjectStorageProviderRegistry registry = new ObjectStorageProviderRegistry("primary", providers);

        ObjectStorageProperties storageProps = buildStorageProperties("cheeseim-media", "cheeseim-archive");
        MediaProperties mediaProps = new MediaProperties();
        mediaProps.getStorage().setAutoCreateBuckets(true);
        mediaProps.getStorage().setAvatarBucket("cheeseim-avatar");
        mediaProps.getStorage().setProfileByType(Map.of(MediaType.VIDEO, "archive"));
        mediaProps.getStorage().setBucketByType(Map.of(MediaType.FILE, "cheeseim-files"));

        MediaBucketInitializer initializer = new MediaBucketInitializer(registry, storageProps, mediaProps);
        initializer.afterSingletonsInstantiated();

        verify(primary, times(1)).ensureBucketExists("cheeseim-media");
        verify(primary, times(1)).ensureBucketExists("cheeseim-avatar");
        verify(primary, times(1)).ensureBucketExists("cheeseim-files");
        verify(archive, times(1)).ensureBucketExists("cheeseim-archive");
    }

    private static ObjectStorageProvider mockProvider() {
        ObjectStorageProvider provider = mock(ObjectStorageProvider.class);
        when(provider.providerId()).thenReturn("s3");
        when(provider.capabilities()).thenReturn(new ObjectStorageCapabilities(
                true, true, true, true, true, true, 5L * 1024L * 1024L, 10_000, 5L * 1024L * 1024L * 1024L));
        return provider;
    }

    private static ObjectStorageProperties buildStorageProperties(String primaryBucket, String archiveBucket) {
        ObjectStorageProperties props = new ObjectStorageProperties();
        props.setDefaultProfile("primary");
        Map<String, ObjectStorageProviderProperties> map = new LinkedHashMap<>();
        ObjectStorageProviderProperties primaryCfg = new ObjectStorageProviderProperties();
        primaryCfg.setProvider("s3");
        primaryCfg.setBucket(primaryBucket);
        map.put("primary", primaryCfg);
        if (archiveBucket != null) {
            ObjectStorageProviderProperties archiveCfg = new ObjectStorageProviderProperties();
            archiveCfg.setProvider("s3");
            archiveCfg.setBucket(archiveBucket);
            map.put("archive", archiveCfg);
        }
        props.setProviders(map);
        return props;
    }
}
