package com.cheeseocean.im.common.core.objectstorage;

import com.cheeseocean.im.common.core.objectstorage.model.AbortUploadRequest;
import com.cheeseocean.im.common.core.objectstorage.model.CompleteUploadRequest;
import com.cheeseocean.im.common.core.objectstorage.model.CompletedPart;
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

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 共享对象存储 Provider 行为契约测试（TCK）。
 * 所有 {@link ObjectStorageProvider} 实现（Local / S3 等）均应继承本基类以验证语义等价。
 *
 * @author xxxcrel
 */
public abstract class AbstractObjectStorageProviderContractTest {

    protected abstract ObjectStorageProvider provider();

    protected abstract String testBucket();

    protected abstract String executePut(UploadPlan plan, byte[] content);

    protected abstract String executePutPart(UploadPartPlan plan, byte[] content);

    protected abstract byte[] executeGet(DownloadGrant grant);

    @Test
    void capabilitiesAndHealthCheckShouldBeValid() {
        assertThat(provider().providerId()).isNotBlank();
        ObjectStorageCapabilities capabilities = provider().capabilities();
        assertThat(capabilities).isNotNull();
        assertThat(capabilities.maxSingleObjectBytes()).isPositive();

        ObjectStorageHealthStatus health = provider().healthCheck();
        assertThat(health).isNotNull();
        assertThat(health.healthy()).isTrue();
        assertThat(health.providerId()).isEqualTo(provider().providerId());
        assertThat(health.checkedAt()).isNotNull();
    }

    @Test
    void putUploadHeadReadRangeAndDownloadShouldRoundTrip() {
        ObjectKey key = new ObjectKey(testBucket(), "default/image/2026/12/" + UUID.randomUUID() + ".png");
        byte[] pngHeader = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
        byte[] body = "cheeseim-image-payload".getBytes(StandardCharsets.UTF_8);
        byte[] payload = concat(pngHeader, body);

        UploadPlan plan = provider().createUploadPlan(new UploadRequest(
                key,
                "image/png",
                payload.length,
                null,
                UploadMode.PUT,
                Duration.ofMinutes(5),
                Map.of("origin", "tck")));

        assertThat(plan.uploadMode()).isEqualTo(UploadMode.PUT);
        assertThat(plan.uploadUrl()).isNotBlank();
        assertThat(plan.httpMethod()).isEqualTo("PUT");
        assertThat(plan.expiresAt()).isAfter(Instant.now().minusSeconds(1));
        long distinctLowerHeaders = plan.headers().keySet().stream()
                .map(k -> k.toLowerCase(Locale.ROOT))
                .distinct()
                .count();
        assertThat(distinctLowerHeaders).isEqualTo(plan.headers().size());

        String etag = executePut(plan, payload);
        assertThat(etag).isNotBlank();

        StorageObjectMetadata meta = provider().headObject(key);
        assertThat(meta.objectKey()).isEqualTo(key);
        assertThat(meta.contentLength()).isEqualTo(payload.length);
        assertThat(meta.contentType()).isEqualTo("image/png");
        assertThat(meta.etag()).isNotBlank();
        assertThat(meta.userMetadata()).containsEntry("origin", "tck");

        assertThat(provider().readRange(key, 0L, 8)).isEqualTo(pngHeader);
        assertThat(provider().readRange(key, 8L, 8)).isEqualTo("cheeseim".getBytes(StandardCharsets.UTF_8));
        assertThat(provider().readRange(key, payload.length - 4L, 64))
                .isEqualTo("load".getBytes(StandardCharsets.UTF_8));
        assertThat(provider().readRange(key, payload.length, 16)).isEmpty();

        DownloadGrant grant = provider().createDownloadGrant(new DownloadRequest(
                key,
                Duration.ofMinutes(5),
                "image/png",
                "inline"));
        assertThat(grant.downloadUrl()).isNotBlank();
        assertThat(grant.expiresAt()).isAfter(Instant.now().minusSeconds(1));
        assertThat(executeGet(grant)).isEqualTo(payload);
    }

    @Test
    void serverSidePutObjectAndBoundedReadBytesShouldRoundTrip() {
        ObjectKey key = new ObjectKey(testBucket(), "default/image/2026/12/" + UUID.randomUUID() + "_thumb.png");
        byte[] thumbBytes = "thumbnail-binary-content".getBytes(StandardCharsets.UTF_8);

        provider().putObject(key, thumbBytes, "image/png", Map.of("variant", "thumbnail"));

        StorageObjectMetadata meta = provider().headObject(key);
        assertThat(meta.contentLength()).isEqualTo(thumbBytes.length);
        assertThat(meta.contentType()).isEqualTo("image/png");
        assertThat(provider().readBytes(key, thumbBytes.length + 16)).isEqualTo(thumbBytes);
        assertThatThrownBy(() -> provider().readBytes(key, 4))
                .isInstanceOf(ObjectStorageException.class)
                .extracting(ex -> ((ObjectStorageException) ex).getErrorCode())
                .isEqualTo(ObjectStorageErrorCode.INVALID_ARGUMENT);
    }

    @Test
    void multipartUploadShouldAssemblePartsInPartNumberOrder() {
        if (!provider().capabilities().multipartUpload()) {
            return;
        }
        ObjectKey key = new ObjectKey(testBucket(), "default/file/2026/12/" + UUID.randomUUID() + ".bin");
        byte[] part1 = "first-chunk-".getBytes(StandardCharsets.UTF_8);
        byte[] part2 = "second-chunk-".getBytes(StandardCharsets.UTF_8);
        byte[] part3 = "third-chunk".getBytes(StandardCharsets.UTF_8);
        byte[] expected = concat(concat(part1, part2), part3);

        UploadPlan plan = provider().createUploadPlan(new UploadRequest(
                key,
                "application/pdf",
                expected.length,
                null,
                UploadMode.MULTIPART,
                Duration.ofMinutes(10),
                Map.of("doc", "spec")));
        assertThat(plan.uploadMode()).isEqualTo(UploadMode.MULTIPART);
        assertThat(plan.providerUploadId()).isNotBlank();

        UploadPartPlan p2 = provider().createUploadPartPlan(new UploadPartRequest(
                key, plan.providerUploadId(), 2, part2.length, Duration.ofMinutes(5)));
        UploadPartPlan p1 = provider().createUploadPartPlan(new UploadPartRequest(
                key, plan.providerUploadId(), 1, part1.length, Duration.ofMinutes(5)));
        UploadPartPlan p3 = provider().createUploadPartPlan(new UploadPartRequest(
                key, plan.providerUploadId(), 3, part3.length, Duration.ofMinutes(5)));

        String etag2 = executePutPart(p2, part2);
        String etag1 = executePutPart(p1, part1);
        String etag3 = executePutPart(p3, part3);

        provider().completeMultipartUpload(new CompleteUploadRequest(
                key,
                plan.providerUploadId(),
                List.of(
                        new CompletedPart(3, etag3),
                        new CompletedPart(1, etag1),
                        new CompletedPart(2, etag2))));

        StorageObjectMetadata meta = provider().headObject(key);
        assertThat(meta.contentLength()).isEqualTo(expected.length);
        assertThat(meta.contentType()).isEqualTo("application/pdf");

        DownloadGrant grant = provider().createDownloadGrant(new DownloadRequest(
                key,
                Duration.ofMinutes(5),
                null,
                "attachment; filename=\"spec.pdf\""));
        assertThat(executeGet(grant)).isEqualTo(expected);
    }

    @Test
    void abortMultipartUploadShouldPreventCompletionAndBeIdempotent() {
        if (!provider().capabilities().multipartUpload()) {
            return;
        }
        ObjectKey key = new ObjectKey(testBucket(), "default/file/2026/12/" + UUID.randomUUID() + ".bin");
        byte[] part1 = "partial-data".getBytes(StandardCharsets.UTF_8);

        UploadPlan plan = provider().createUploadPlan(new UploadRequest(
                key,
                "application/octet-stream",
                part1.length,
                null,
                UploadMode.MULTIPART,
                Duration.ofMinutes(10),
                Map.of()));
        UploadPartPlan p1 = provider().createUploadPartPlan(new UploadPartRequest(
                key, plan.providerUploadId(), 1, part1.length, Duration.ofMinutes(5)));
        String etag1 = executePutPart(p1, part1);

        AbortUploadRequest abortRequest = new AbortUploadRequest(key, plan.providerUploadId());
        provider().abortMultipartUpload(abortRequest);
        provider().abortMultipartUpload(abortRequest);

        assertThatThrownBy(() -> provider().completeMultipartUpload(new CompleteUploadRequest(
                key, plan.providerUploadId(), List.of(new CompletedPart(1, etag1)))))
                .isInstanceOf(ObjectStorageException.class)
                .extracting(ex -> ((ObjectStorageException) ex).getErrorCode())
                .isEqualTo(ObjectStorageErrorCode.UPLOAD_SESSION_NOT_FOUND);

        assertThatThrownBy(() -> provider().headObject(key))
                .isInstanceOf(ObjectStorageException.class)
                .extracting(ex -> ((ObjectStorageException) ex).getErrorCode())
                .isEqualTo(ObjectStorageErrorCode.OBJECT_NOT_FOUND);
    }

    @Test
    void copyObjectShouldDuplicateBytesAndAllowMetadataOverride() {
        if (!provider().capabilities().objectCopy()) {
            return;
        }
        ObjectKey source = new ObjectKey(testBucket(), "default/file/2026/12/" + UUID.randomUUID() + "-src.txt");
        ObjectKey target = new ObjectKey(testBucket(), "default/file/2026/12/" + UUID.randomUUID() + "-dst.txt");
        byte[] payload = "copy-target-bytes".getBytes(StandardCharsets.UTF_8);

        UploadPlan plan = provider().createUploadPlan(new UploadRequest(
                source,
                "text/plain",
                payload.length,
                null,
                UploadMode.PUT,
                Duration.ofMinutes(5),
                Map.of("k", "v1")));
        executePut(plan, payload);

        provider().copyObject(new CopyObjectRequest(source, target, "text/markdown", Map.of("k", "v2")));

        StorageObjectMetadata copied = provider().headObject(target);
        assertThat(copied.contentLength()).isEqualTo(payload.length);
        assertThat(copied.contentType()).isEqualTo("text/markdown");
        assertThat(copied.userMetadata()).containsEntry("k", "v2");

        DownloadGrant grant = provider().createDownloadGrant(new DownloadRequest(
                target, Duration.ofMinutes(5), null, null));
        assertThat(executeGet(grant)).isEqualTo(payload);
    }

    @Test
    void deleteObjectShouldRemoveObjectAndBeIdempotent() {
        ObjectKey key = new ObjectKey(testBucket(), "default/image/2026/12/" + UUID.randomUUID() + ".jpg");
        byte[] payload = "ephemeral".getBytes(StandardCharsets.UTF_8);

        UploadPlan plan = provider().createUploadPlan(new UploadRequest(
                key, "image/jpeg", payload.length, null, UploadMode.PUT, Duration.ofMinutes(5), Map.of()));
        executePut(plan, payload);
        assertThat(provider().headObject(key).contentLength()).isEqualTo(payload.length);

        provider().deleteObject(key);
        provider().deleteObject(key);

        assertThatThrownBy(() -> provider().headObject(key))
                .isInstanceOf(ObjectStorageException.class)
                .extracting(ex -> ((ObjectStorageException) ex).getErrorCode())
                .isEqualTo(ObjectStorageErrorCode.OBJECT_NOT_FOUND);
    }

    @Test
    void headAndReadRangeOnMissingObjectShouldThrowObjectNotFound() {
        ObjectKey missing = new ObjectKey(testBucket(), "default/missing/" + UUID.randomUUID());

        assertThatThrownBy(() -> provider().headObject(missing))
                .isInstanceOf(ObjectStorageException.class)
                .extracting(ex -> ((ObjectStorageException) ex).getErrorCode())
                .isEqualTo(ObjectStorageErrorCode.OBJECT_NOT_FOUND);

        assertThatThrownBy(() -> provider().readRange(missing, 0L, 16))
                .isInstanceOf(ObjectStorageException.class)
                .extracting(ex -> ((ObjectStorageException) ex).getErrorCode())
                .isEqualTo(ObjectStorageErrorCode.OBJECT_NOT_FOUND);
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] out = new byte[first.length + second.length];
        System.arraycopy(first, 0, out, 0, first.length);
        System.arraycopy(second, 0, out, first.length, second.length);
        return out;
    }
}
