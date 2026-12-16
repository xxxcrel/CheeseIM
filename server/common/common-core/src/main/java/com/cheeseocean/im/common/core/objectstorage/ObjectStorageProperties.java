package com.cheeseocean.im.common.core.objectstorage;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 对象存储多 Profile 根配置，绑定 {@code cheeseim.object-storage.*}。
 *
 * @author xxxcrel
 */
@ConfigurationProperties(prefix = "cheeseim.object-storage")
public class ObjectStorageProperties {

    /** 默认激活的逻辑存储 Profile（如 {@code primary}）。 */
    private String defaultProfile = "primary";

    /** 逻辑存储 Profile 名称到 Provider 配置的映射。 */
    private Map<String, ObjectStorageProviderProperties> providers = new LinkedHashMap<>();

    public String getDefaultProfile() {
        return defaultProfile;
    }

    public void setDefaultProfile(String defaultProfile) {
        this.defaultProfile = defaultProfile;
    }

    public Map<String, ObjectStorageProviderProperties> getProviders() {
        return providers;
    }

    public void setProviders(Map<String, ObjectStorageProviderProperties> providers) {
        this.providers = providers == null ? new LinkedHashMap<>() : new LinkedHashMap<>(providers);
    }
}
