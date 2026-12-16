package com.cheeseocean.im.objectstorage.local;

import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProvider;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProviderFactory;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProviderProperties;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Path;

/**
 * 本地文件系统对象存储 Provider 工厂，对应 {@code provider=local}。
 *
 * @author xxxcrel
 */
public class LocalObjectStorageProviderFactory implements ObjectStorageProviderFactory {

    private final ObjectMapper objectMapper;

    public LocalObjectStorageProviderFactory(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
    }

    @Override
    public String providerId() {
        return LocalObjectStorageProvider.PROVIDER_ID;
    }

    @Override
    public ObjectStorageProvider create(String profile, ObjectStorageProviderProperties properties) {
        if (properties == null || properties.getRootPath() == null || properties.getRootPath().isBlank()) {
            throw new IllegalStateException(
                    "cheeseim.object-storage.providers." + profile + ".root-path must be configured for local provider");
        }
        return new LocalObjectStorageProvider(
                profile,
                Path.of(properties.getRootPath().trim()),
                properties.getTransferBaseUrl(),
                properties.getTransferTokenSecret(),
                objectMapper);
    }
}
