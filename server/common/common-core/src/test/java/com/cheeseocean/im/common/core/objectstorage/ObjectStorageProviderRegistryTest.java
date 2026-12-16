package com.cheeseocean.im.common.core.objectstorage;

import com.cheeseocean.im.common.core.objectstorage.model.AbortUploadRequest;
import com.cheeseocean.im.common.core.objectstorage.model.CompleteUploadRequest;
import com.cheeseocean.im.common.core.objectstorage.model.CopyObjectRequest;
import com.cheeseocean.im.common.core.objectstorage.model.DownloadGrant;
import com.cheeseocean.im.common.core.objectstorage.model.DownloadRequest;
import com.cheeseocean.im.common.core.objectstorage.model.ObjectKey;
import com.cheeseocean.im.common.core.objectstorage.model.ObjectStorageHealthStatus;
import com.cheeseocean.im.common.core.objectstorage.model.StorageObjectMetadata;
import com.cheeseocean.im.common.core.objectstorage.model.UploadPartPlan;
import com.cheeseocean.im.common.core.objectstorage.model.UploadPartRequest;
import com.cheeseocean.im.common.core.objectstorage.model.UploadPlan;
import com.cheeseocean.im.common.core.objectstorage.model.UploadRequest;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ObjectStorageProviderRegistryTest {

    private static final ObjectStorageCapabilities STUB_CAPS = new ObjectStorageCapabilities(
            true, true, true, true, true, true, 5L * 1024 * 1024, 10_000, 5L * 1024 * 1024 * 1024);

    @Test
    void shouldRouteMultipleProfilesAndAggregateHealth() {
        ObjectStorageProperties properties = new ObjectStorageProperties();
        properties.setDefaultProfile("primary");

        ObjectStorageProviderProperties primaryCfg = new ObjectStorageProviderProperties();
        primaryCfg.setProvider("stub-s3");
        ObjectStorageProviderProperties backupCfg = new ObjectStorageProviderProperties();
        backupCfg.setProvider("stub-s3");

        Map<String, ObjectStorageProviderProperties> configs = new LinkedHashMap<>();
        configs.put("primary", primaryCfg);
        configs.put("backup", backupCfg);
        properties.setProviders(configs);

        ObjectStorageProviderFactory factory = new ObjectStorageProviderFactory() {
            @Override
            public String providerId() {
                return "stub-s3";
            }

            @Override
            public ObjectStorageProvider create(String profile, ObjectStorageProviderProperties cfg) {
                return new StubProvider(profile, "stub-s3", !"backup".equals(profile));
            }
        };

        ObjectStorageProviderRegistry registry = ObjectStorageProviderRegistry.fromProperties(properties, List.of(factory));

        assertThat(registry.getDefaultProfile()).isEqualTo("primary");
        assertThat(registry.profileNames()).containsExactly("primary", "backup");
        assertThat(registry.getProvider(null)).isSameAs(registry.getDefaultProvider());
        assertThat(registry.getProvider("backup").providerId()).isEqualTo("stub-s3");
        assertThat(registry.getCapabilities("primary")).isEqualTo(STUB_CAPS);

        Map<String, ObjectStorageHealthStatus> healthMap = registry.checkAll();
        assertThat(healthMap.get("primary").healthy()).isTrue();
        assertThat(healthMap.get("backup").healthy()).isFalse();

        Health aggregated = ObjectStorageAutoConfiguration.aggregate(registry);
        assertThat(aggregated.getStatus()).isEqualTo(Status.DOWN);
        assertThat(aggregated.getDetails()).containsKeys("primary", "backup");
    }

    @Test
    void shouldFailFastOnUnknownProviderOrMissingDefaultProfile() {
        ObjectStorageProperties properties = new ObjectStorageProperties();
        properties.setDefaultProfile("primary");
        ObjectStorageProviderProperties primaryCfg = new ObjectStorageProviderProperties();
        primaryCfg.setProvider("s3");
        properties.setProviders(Map.of("primary", primaryCfg));

        assertThatThrownBy(() -> ObjectStorageProviderRegistry.fromProperties(properties, List.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No ObjectStorageProviderFactory registered for provider 's3'");

        assertThatThrownBy(() -> new ObjectStorageProviderRegistry(
                "missing",
                Map.of("primary", new StubProvider("primary", "stub", true))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Default object storage profile 'missing' is not configured");
    }

    @Test
    void shouldRejectUnknownProfileLookupAndPathTraversalObjectKey() {
        ObjectStorageProviderRegistry registry = new ObjectStorageProviderRegistry(
                "primary",
                Map.of("primary", new StubProvider("primary", "stub", true)));

        assertThatThrownBy(() -> registry.getProvider("cold"))
                .isInstanceOf(ObjectStorageException.class)
                .extracting(ex -> ((ObjectStorageException) ex).getErrorCode())
                .isEqualTo(ObjectStorageErrorCode.PROFILE_NOT_FOUND);

        assertThatThrownBy(() -> new ObjectKey("bucket", "../etc/passwd"))
                .isInstanceOf(ObjectStorageException.class)
                .extracting(ex -> ((ObjectStorageException) ex).getErrorCode())
                .isEqualTo(ObjectStorageErrorCode.INVALID_ARGUMENT);

        assertThatThrownBy(() -> new ObjectKey("bucket", "/leading/slash.png"))
                .isInstanceOf(ObjectStorageException.class)
                .extracting(ex -> ((ObjectStorageException) ex).getErrorCode())
                .isEqualTo(ObjectStorageErrorCode.INVALID_ARGUMENT);

        assertThatThrownBy(() -> new ObjectKey("bad/bucket", "a/b.png"))
                .isInstanceOf(ObjectStorageException.class)
                .extracting(ex -> ((ObjectStorageException) ex).getErrorCode())
                .isEqualTo(ObjectStorageErrorCode.INVALID_ARGUMENT);
    }

    private static final class StubProvider implements ObjectStorageProvider {
        private final String profile;
        private final String providerId;
        private final boolean healthy;

        private StubProvider(String profile, String providerId, boolean healthy) {
            this.profile = profile;
            this.providerId = providerId;
            this.healthy = healthy;
        }

        @Override
        public String providerId() {
            return providerId;
        }

        @Override
        public ObjectStorageCapabilities capabilities() {
            return STUB_CAPS;
        }

        @Override
        public UploadPlan createUploadPlan(UploadRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public UploadPartPlan createUploadPartPlan(UploadPartRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public StorageObjectMetadata headObject(ObjectKey key) {
            throw new UnsupportedOperationException();
        }

        @Override
        public byte[] readRange(ObjectKey key, long offset, int length) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void putObject(ObjectKey key, byte[] content, String contentType, Map<String, String> metadata) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void completeMultipartUpload(CompleteUploadRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void abortMultipartUpload(AbortUploadRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public DownloadGrant createDownloadGrant(DownloadRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void deleteObject(ObjectKey key) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void copyObject(CopyObjectRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ObjectStorageHealthStatus healthCheck() {
            return new ObjectStorageHealthStatus(healthy, profile, providerId, healthy ? "ok" : "down", Instant.now());
        }
    }
}
