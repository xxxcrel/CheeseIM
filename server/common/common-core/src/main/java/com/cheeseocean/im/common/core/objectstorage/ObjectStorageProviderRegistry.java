package com.cheeseocean.im.common.core.objectstorage;

import com.cheeseocean.im.common.core.objectstorage.model.ObjectStorageHealthStatus;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 逻辑存储 Profile 注册中心：负责按 {@code storageProfile} 路由至已初始化的 {@link ObjectStorageProvider}，
 * 并在装配阶段对未声明 Provider 或缺失默认 Profile 执行 fail-fast 校验，禁止静默降级到其他存储。
 *
 * @author xxxcrel
 */
public class ObjectStorageProviderRegistry implements ObjectStorageHealthProbe {

    private final String defaultProfile;
    private final Map<String, ObjectStorageProvider> providers;

    public ObjectStorageProviderRegistry(String defaultProfile, Map<String, ObjectStorageProvider> providers) {
        if (providers == null || providers.isEmpty()) {
            throw new IllegalStateException("At least one object storage profile must be registered");
        }
        Map<String, ObjectStorageProvider> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, ObjectStorageProvider> entry : providers.entrySet()) {
            String profile = normalizeProfile(entry.getKey());
            ObjectStorageProvider provider = entry.getValue();
            if (provider == null) {
                throw new IllegalStateException("ObjectStorageProvider must not be null for profile: " + profile);
            }
            if (provider.providerId() == null || provider.providerId().isBlank()) {
                throw new IllegalStateException("providerId must not be blank for profile: " + profile);
            }
            if (provider.capabilities() == null) {
                throw new IllegalStateException("capabilities must not be null for profile: " + profile);
            }
            if (normalized.putIfAbsent(profile, provider) != null) {
                throw new IllegalStateException("Duplicate object storage profile: " + profile);
            }
        }
        String resolvedDefault = normalizeProfile(defaultProfile);
        if (!normalized.containsKey(resolvedDefault)) {
            throw new IllegalStateException(
                    "Default object storage profile '" + resolvedDefault + "' is not configured; available=" + normalized.keySet());
        }
        this.defaultProfile = resolvedDefault;
        this.providers = Collections.unmodifiableMap(normalized);
    }

    /**
     * 基于多 Profile 配置与已加载工厂集合构建注册中心。
     * 任一 Profile 引用的 {@code provider} 未找到对应工厂或初始化失败时立即抛出异常。
     */
    public static ObjectStorageProviderRegistry fromProperties(
            ObjectStorageProperties properties,
            List<ObjectStorageProviderFactory> factories) {
        if (properties == null || properties.getProviders().isEmpty()) {
            throw new IllegalStateException("cheeseim.object-storage.providers must not be empty");
        }
        Map<String, ObjectStorageProviderFactory> factoryById = new LinkedHashMap<>();
        if (factories != null) {
            for (ObjectStorageProviderFactory factory : factories) {
                if (factory == null) {
                    continue;
                }
                String providerId = normalizeProviderId(factory.providerId());
                if (factoryById.putIfAbsent(providerId, factory) != null) {
                    throw new IllegalStateException("Duplicate ObjectStorageProviderFactory for providerId: " + providerId);
                }
            }
        }
        Map<String, ObjectStorageProvider> resolved = new LinkedHashMap<>();
        for (Map.Entry<String, ObjectStorageProviderProperties> entry : properties.getProviders().entrySet()) {
            String profile = normalizeProfile(entry.getKey());
            ObjectStorageProviderProperties config = entry.getValue();
            if (config == null) {
                throw new IllegalStateException("Object storage config must not be null for profile: " + profile);
            }
            String providerId = normalizeProviderId(config.getProvider());
            ObjectStorageProviderFactory factory = factoryById.get(providerId);
            if (factory == null) {
                throw new IllegalStateException(
                        "No ObjectStorageProviderFactory registered for provider '" + providerId
                                + "' (profile='" + profile + "', available=" + factoryById.keySet() + ")");
            }
            ObjectStorageProvider provider = factory.create(profile, config);
            if (provider == null) {
                throw new IllegalStateException(
                        "ObjectStorageProviderFactory '" + providerId + "' returned null for profile: " + profile);
            }
            String actualProviderId = normalizeProviderId(provider.providerId());
            if (!providerId.equals(actualProviderId)) {
                throw new IllegalStateException(
                        "ObjectStorageProviderFactory '" + providerId + "' produced mismatched providerId '"
                                + actualProviderId + "' for profile: " + profile);
            }
            resolved.put(profile, provider);
        }
        return new ObjectStorageProviderRegistry(properties.getDefaultProfile(), resolved);
    }

    public String getDefaultProfile() {
        return defaultProfile;
    }

    public ObjectStorageProvider getDefaultProvider() {
        return providers.get(defaultProfile);
    }

    public ObjectStorageProvider getProvider(String storageProfile) {
        String key = (storageProfile == null || storageProfile.isBlank())
                ? defaultProfile
                : storageProfile.trim();
        ObjectStorageProvider provider = providers.get(key);
        if (provider == null) {
            throw new ObjectStorageException(
                    ObjectStorageErrorCode.PROFILE_NOT_FOUND,
                    "Unknown object storage profile: " + key);
        }
        return provider;
    }

    public ObjectStorageCapabilities getCapabilities(String storageProfile) {
        return getProvider(storageProfile).capabilities();
    }

    public boolean hasProfile(String storageProfile) {
        if (storageProfile == null || storageProfile.isBlank()) {
            return false;
        }
        return providers.containsKey(storageProfile.trim());
    }

    public Set<String> profileNames() {
        return providers.keySet();
    }

    @Override
    public Map<String, ObjectStorageHealthStatus> checkAll() {
        Map<String, ObjectStorageHealthStatus> results = new LinkedHashMap<>();
        for (Map.Entry<String, ObjectStorageProvider> entry : providers.entrySet()) {
            String profile = entry.getKey();
            ObjectStorageProvider provider = entry.getValue();
            ObjectStorageHealthStatus status;
            try {
                ObjectStorageHealthStatus raw = provider.healthCheck();
                status = raw != null
                        ? raw
                        : new ObjectStorageHealthStatus(false, profile, provider.providerId(), "Health check returned null", Instant.now());
            } catch (RuntimeException ex) {
                status = new ObjectStorageHealthStatus(
                        false,
                        profile,
                        provider.providerId(),
                        "Health check failed (" + ex.getClass().getSimpleName() + ")",
                        Instant.now());
            }
            results.put(profile, status);
        }
        return Collections.unmodifiableMap(results);
    }

    private static String normalizeProfile(String profile) {
        if (profile == null || profile.isBlank()) {
            throw new IllegalStateException("Object storage profile name must not be blank");
        }
        return profile.trim();
    }

    private static String normalizeProviderId(String providerId) {
        if (providerId == null || providerId.isBlank()) {
            throw new IllegalStateException("Object storage providerId must not be blank");
        }
        return providerId.trim().toLowerCase(Locale.ROOT);
    }
}
