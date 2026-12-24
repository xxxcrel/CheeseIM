package com.cheeseocean.im.objectstorage.local;

import com.cheeseocean.im.common.core.objectstorage.AbstractObjectStorageProviderContractTest;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageErrorCode;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageException;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProperties;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProvider;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProviderProperties;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProviderRegistry;
import com.cheeseocean.im.common.core.objectstorage.UploadMode;
import com.cheeseocean.im.common.core.objectstorage.model.CompleteUploadRequest;
import com.cheeseocean.im.common.core.objectstorage.model.CompletedPart;
import com.cheeseocean.im.common.core.objectstorage.model.DownloadGrant;
import com.cheeseocean.im.common.core.objectstorage.model.ObjectKey;
import com.cheeseocean.im.common.core.objectstorage.model.UploadPartPlan;
import com.cheeseocean.im.common.core.objectstorage.model.UploadPartRequest;
import com.cheeseocean.im.common.core.objectstorage.model.UploadPlan;
import com.cheeseocean.im.common.core.objectstorage.model.UploadRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalObjectStorageProviderContractTest extends AbstractObjectStorageProviderContractTest {

    private static final String TEST_SECRET = "cheeseim-local-transfer-token-secret-32bytes-ok";

    @TempDir
    Path tempDir;

    private LocalObjectStorageProvider localProvider;

    @BeforeEach
    void setUp() {
        this.localProvider = new LocalObjectStorageProvider(
                "primary",
                tempDir,
                "/api/im/media/local-transfer",
                TEST_SECRET,
                new ObjectMapper());
    }

    @Override
    protected ObjectStorageProvider provider() {
        return localProvider;
    }

    @Override
    protected String testBucket() {
        return "cheeseim-media";
    }

    @Override
    protected String executePut(UploadPlan plan, byte[] content) {
        return localProvider.executePut(LocalObjectStorageProvider.extractTokenFromUrl(plan.uploadUrl()), content);
    }

    @Override
    protected String executePutPart(UploadPartPlan plan, byte[] content) {
        return localProvider.executePutPart(LocalObjectStorageProvider.extractTokenFromUrl(plan.uploadUrl()), content);
    }

    @Override
    protected byte[] executeGet(DownloadGrant grant) {
        return localProvider.executeGet(LocalObjectStorageProvider.extractTokenFromUrl(grant.downloadUrl())).content();
    }

    @Test
    void shouldRejectTamperedOrWrongOperationTransferToken() {
        ObjectKey key = new ObjectKey(testBucket(), "default/file/2026/12/token-check.txt");
        UploadPlan plan = localProvider.createUploadPlan(new UploadRequest(
                key, "text/plain", 5L, null, UploadMode.PUT, Duration.ofMinutes(5), Map.of()));
        String putToken = LocalObjectStorageProvider.extractTokenFromUrl(plan.uploadUrl());

        assertThatThrownBy(() -> localProvider.executeGet(putToken))
                .isInstanceOf(ObjectStorageException.class)
                .extracting(ex -> ((ObjectStorageException) ex).getErrorCode())
                .isEqualTo(ObjectStorageErrorCode.INVALID_TOKEN);

        assertThatThrownBy(() -> localProvider.executePut(putToken + "x", "hello".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(ObjectStorageException.class)
                .extracting(ex -> ((ObjectStorageException) ex).getErrorCode())
                .isEqualTo(ObjectStorageErrorCode.INVALID_TOKEN);
    }

    @Test
    void shouldRejectMismatchedPartEtagOnMultipartComplete() {
        ObjectKey key = new ObjectKey(testBucket(), "default/file/2026/12/bad-etag.bin");
        UploadPlan plan = localProvider.createUploadPlan(new UploadRequest(
                key, "application/octet-stream", 4L, null, UploadMode.MULTIPART, Duration.ofMinutes(5), Map.of()));
        UploadPartPlan p1 = localProvider.createUploadPartPlan(new UploadPartRequest(
                key, plan.providerUploadId(), 1, 4L, Duration.ofMinutes(5)));
        executePutPart(p1, "abcd".getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> localProvider.completeMultipartUpload(new CompleteUploadRequest(
                key, plan.providerUploadId(), List.of(new CompletedPart(1, "deadbeef")))))
                .isInstanceOf(ObjectStorageException.class)
                .extracting(ex -> ((ObjectStorageException) ex).getErrorCode())
                .isEqualTo(ObjectStorageErrorCode.PART_INVALID);
    }

    @Test
    void shouldWireMultiProfileRegistryThroughLocalFactory() {
        ObjectStorageProperties props = new ObjectStorageProperties();
        props.setDefaultProfile("primary");

        ObjectStorageProviderProperties primaryCfg = new ObjectStorageProviderProperties();
        primaryCfg.setProvider("local");
        primaryCfg.setRootPath(tempDir.resolve("profile-primary").toString());
        primaryCfg.setTransferTokenSecret(TEST_SECRET);

        ObjectStorageProviderProperties backupCfg = new ObjectStorageProviderProperties();
        backupCfg.setProvider("local");
        backupCfg.setRootPath(tempDir.resolve("profile-backup").toString());
        backupCfg.setTransferTokenSecret(TEST_SECRET);

        props.setProviders(Map.of("primary", primaryCfg, "backup", backupCfg));

        LocalObjectStorageProviderFactory factory = new LocalObjectStorageProviderFactory(new ObjectMapper());
        ObjectStorageProviderRegistry registry = ObjectStorageProviderRegistry.fromProperties(props, List.of(factory));

        assertThat(registry.getDefaultProvider().providerId()).isEqualTo("local");
        assertThat(registry.getProvider("backup").healthCheck().healthy()).isTrue();

        ObjectStorageProviderProperties missingRoot = new ObjectStorageProviderProperties();
        missingRoot.setProvider("local");
        assertThatThrownBy(() -> factory.create("broken", missingRoot))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("root-path");
    }

    @Test
    void shouldEnsureLocalBucketDirectoriesAndRejectTraversal() {
        localProvider.ensureBucketExists("cheeseim-avatar");
        assertThat(tempDir.resolve("objects").resolve("cheeseim-avatar")).isDirectory();
        assertThat(tempDir.resolve("meta").resolve("cheeseim-avatar")).isDirectory();

        assertThatThrownBy(() -> localProvider.ensureBucketExists("../escape"))
                .isInstanceOf(ObjectStorageException.class)
                .extracting(ex -> ((ObjectStorageException) ex).getErrorCode())
                .isEqualTo(ObjectStorageErrorCode.INVALID_ARGUMENT);
    }
}
