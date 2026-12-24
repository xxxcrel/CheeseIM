package com.cheeseocean.im.objectstorage.s3;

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
import com.cheeseocean.im.common.core.objectstorage.model.DownloadRequest;
import com.cheeseocean.im.common.core.objectstorage.model.ObjectKey;
import com.cheeseocean.im.common.core.objectstorage.model.UploadPartPlan;
import com.cheeseocean.im.common.core.objectstorage.model.UploadPartRequest;
import com.cheeseocean.im.common.core.objectstorage.model.UploadPlan;
import com.cheeseocean.im.common.core.objectstorage.model.UploadRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class S3ObjectStorageProviderContractTest extends AbstractObjectStorageProviderContractTest {

    private EmbeddedS3TestServer server;
    private S3ObjectStorageProvider s3Provider;
    private HttpClient httpClient;

    @BeforeEach
    void setUp() throws Exception {
        this.server = new EmbeddedS3TestServer();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        this.s3Provider = (S3ObjectStorageProvider) new S3ObjectStorageProviderFactory()
                .create("primary", buildProperties(server.endpointUrl(), null));
    }

    @AfterEach
    void tearDown() {
        if (s3Provider != null) {
            s3Provider.close();
        }
        if (server != null) {
            server.close();
        }
    }

    @Override
    protected ObjectStorageProvider provider() {
        return s3Provider;
    }

    @Override
    protected String testBucket() {
        return "cheeseim-media";
    }

    @Override
    protected String executePut(UploadPlan plan, byte[] content) {
        return sendPut(plan.uploadUrl(), plan.headers(), content);
    }

    @Override
    protected String executePutPart(UploadPartPlan plan, byte[] content) {
        return sendPut(plan.uploadUrl(), plan.headers(), content);
    }

    @Override
    protected byte[] executeGet(DownloadGrant grant) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(grant.downloadUrl())).GET();
            grant.headers().forEach(builder::header);
            HttpResponse<byte[]> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
            assertThat(response.statusCode()).isEqualTo(200);
            return response.body();
        } catch (Exception ex) {
            throw new AssertionError("Presigned GET failed", ex);
        }
    }

    @Test
    void shouldSeparateInternalEndpointFromPublicPresignerEndpoint() {
        ObjectStorageProviderProperties props = buildProperties(server.endpointUrl(), "https://upload.cheeseim.example");
        try (S3ObjectStorageProvider dualProvider = (S3ObjectStorageProvider) new S3ObjectStorageProviderFactory()
                .create("dual", props)) {
            ObjectKey key = new ObjectKey(testBucket(), "default/image/2026/12/dual.png");
            UploadPlan plan = dualProvider.createUploadPlan(new UploadRequest(
                    key, "image/png", 12L, null, UploadMode.PUT, Duration.ofMinutes(5), Map.of()));
            assertThat(plan.uploadUrl()).startsWith("https://upload.cheeseim.example/cheeseim-media/default/image/2026/12/dual.png");
            assertThat(plan.headers()).doesNotContainKey("Host");

            // 经内网写入对象后，验证下载预签名仍使用公网域名并附带受控响应头查询参数。
            UploadPlan internalPlan = s3Provider.createUploadPlan(new UploadRequest(
                    key, "image/png", 12L, null, UploadMode.PUT, Duration.ofMinutes(5), Map.of()));
            executePut(internalPlan, "hello-public".getBytes(StandardCharsets.UTF_8));

            DownloadGrant grant = dualProvider.createDownloadGrant(new DownloadRequest(
                    key, Duration.ofMinutes(5), "application/octet-stream", "attachment; filename=\"dual.png\""));
            assertThat(grant.downloadUrl()).startsWith("https://upload.cheeseim.example/cheeseim-media/default/image/2026/12/dual.png");
            assertThat(grant.downloadUrl()).contains("response-content-disposition=");
        }
    }

    @Test
    void shouldReportUnhealthyWhenBucketIsUnreachable() {
        assertThat(s3Provider.healthCheck().healthy()).isTrue();

        server.setBucketAvailable(false);
        assertThat(s3Provider.healthCheck().healthy()).isFalse();
        assertThat(s3Provider.healthCheck().providerId()).isEqualTo("s3");
    }

    @Test
    void shouldMapInvalidPartErrorOnMultipartComplete() {
        ObjectKey key = new ObjectKey(testBucket(), "default/file/2026/12/bad-part.bin");
        UploadPlan plan = s3Provider.createUploadPlan(new UploadRequest(
                key, "application/octet-stream", 4L, null, UploadMode.MULTIPART, Duration.ofMinutes(5), Map.of()));
        UploadPartPlan p1 = s3Provider.createUploadPartPlan(new UploadPartRequest(
                key, plan.providerUploadId(), 1, 4L, Duration.ofMinutes(5)));
        executePutPart(p1, "abcd".getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> s3Provider.completeMultipartUpload(new CompleteUploadRequest(
                key, plan.providerUploadId(), List.of(new CompletedPart(1, "wrong-etag")))))
                .isInstanceOf(ObjectStorageException.class)
                .extracting(ex -> ((ObjectStorageException) ex).getErrorCode())
                .isEqualTo(ObjectStorageErrorCode.PART_INVALID);
    }

    @Test
    void shouldWireThroughRegistryAndFailFastOnInvalidConfig() {
        ObjectStorageProperties rootProps = new ObjectStorageProperties();
        rootProps.setDefaultProfile("primary");
        rootProps.setProviders(Map.of("primary", buildProperties(server.endpointUrl(), null)));

        ObjectStorageProviderRegistry registry = ObjectStorageProviderRegistry.fromProperties(
                rootProps, List.of(new S3ObjectStorageProviderFactory()));
        S3ObjectStorageProvider resolved = (S3ObjectStorageProvider) registry.getDefaultProvider();
        try {
            assertThat(resolved.providerId()).isEqualTo("s3");
            assertThat(resolved.healthCheck().healthy()).isTrue();
        } finally {
            resolved.close();
        }

        ObjectStorageProviderProperties missingKey = buildProperties(server.endpointUrl(), null);
        missingKey.getCredentials().setSecretKey("");
        assertThatThrownBy(() -> new S3ObjectStorageProviderFactory().create("broken", missingKey))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("credentials.secret-key");

        ObjectStorageProviderProperties badUri = buildProperties("not-a-uri", null);
        assertThatThrownBy(() -> new S3ObjectStorageProviderFactory().create("broken", badUri))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("scheme and host");
    }

    @Test
    void shouldCreateMissingBucketIdempotently() {
        String missingBucket = "cheeseim-avatar-init";
        server.markBucketMissing(missingBucket);
        assertThat(server.isBucketMissing(missingBucket)).isTrue();

        s3Provider.ensureBucketExists(missingBucket);
        assertThat(server.isBucketMissing(missingBucket)).isFalse();
        assertThat(server.getCreateBucketCount()).isEqualTo(1);

        // 二次调用应仅通过 headBucket 命中并跳过 createBucket
        s3Provider.ensureBucketExists(missingBucket);
        assertThat(server.getCreateBucketCount()).isEqualTo(1);
    }

    private String sendPut(String url, Map<String, String> headers, byte[] content) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(content));
            headers.forEach(builder::header);
            HttpResponse<byte[]> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
            assertThat(response.statusCode()).isEqualTo(200);
            return response.headers().firstValue("ETag").orElseThrow();
        } catch (Exception ex) {
            throw new AssertionError("Presigned PUT failed", ex);
        }
    }

    private ObjectStorageProviderProperties buildProperties(String endpoint, String publicEndpoint) {
        ObjectStorageProviderProperties props = new ObjectStorageProviderProperties();
        props.setProvider("s3");
        props.setEndpoint(endpoint);
        props.setPublicEndpoint(publicEndpoint);
        props.setRegion("us-east-1");
        props.setBucket(testBucket());
        props.setPathStyleAccess(true);
        props.getCredentials().setAccessKey("test-access-key");
        props.getCredentials().setSecretKey("test-secret-key");
        return props;
    }
}
