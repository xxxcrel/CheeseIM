package com.cheeseocean.im.objectstorage.s3;

import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageCapabilities;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageErrorCode;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageException;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProvider;
import com.cheeseocean.im.common.core.objectstorage.UploadMode;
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
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompletedMultipartUpload;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.MetadataDirective;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedGetObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedPutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedUploadPartRequest;
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.UploadPartPresignRequest;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 生产级 S3 兼容对象存储适配器，基于 AWS SDK v2 统一适配 Ceph RGW、MinIO、AWS S3、阿里云 OSS 及腾讯云 COS。
 *
 * <p>支持内网 {@code endpoint}（服务端 {@link S3Client} 控制面调用）与外网 {@code publicEndpoint}
 * （{@link S3Presigner} 客户端直传/直下签名）分离，屏蔽全部 AWS SDK 专属异常与类型。</p>
 *
 * @author xxxcrel
 */
public class S3ObjectStorageProvider implements ObjectStorageProvider, AutoCloseable {

    public static final String PROVIDER_ID = "s3";
    private static final long MIN_PART_SIZE_BYTES = 5L * 1024L * 1024L;
    private static final int MAX_PART_COUNT = 10_000;
    private static final long MAX_SINGLE_OBJECT_BYTES = 5L * 1024L * 1024L * 1024L;
    private static final ObjectStorageCapabilities CAPABILITIES = new ObjectStorageCapabilities(
            true,
            true,
            true,
            true,
            true,
            true,
            MIN_PART_SIZE_BYTES,
            MAX_PART_COUNT,
            MAX_SINGLE_OBJECT_BYTES);

    private final String profile;
    private final String defaultBucket;
    private final S3Client s3Client;
    private final S3Presigner s3Presigner;

    public S3ObjectStorageProvider(
            String profile,
            String defaultBucket,
            S3Client s3Client,
            S3Presigner s3Presigner) {
        if (profile == null || profile.isBlank()) {
            throw new IllegalStateException("profile must not be blank");
        }
        this.profile = profile.trim();
        this.defaultBucket = (defaultBucket == null || defaultBucket.isBlank()) ? null : defaultBucket.trim();
        this.s3Client = Objects.requireNonNull(s3Client, "s3Client must not be null");
        this.s3Presigner = Objects.requireNonNull(s3Presigner, "s3Presigner must not be null");
    }

    @Override
    public String providerId() {
        return PROVIDER_ID;
    }

    @Override
    public ObjectStorageCapabilities capabilities() {
        return CAPABILITIES;
    }

    @Override
    public UploadPlan createUploadPlan(UploadRequest request) {
        if (request == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "request must not be null");
        }
        try {
            if (request.uploadMode() == UploadMode.PUT) {
                PutObjectRequest.Builder putBuilder = PutObjectRequest.builder()
                        .bucket(request.objectKey().bucket())
                        .key(request.objectKey().key())
                        .contentType(request.contentType());
                if (!request.metadata().isEmpty()) {
                    putBuilder.metadata(request.metadata());
                }
                PutObjectPresignRequest presignRequest = PutObjectPresignRequest.builder()
                        .signatureDuration(request.expiresIn())
                        .putObjectRequest(putBuilder.build())
                        .build();
                PresignedPutObjectRequest presigned = s3Presigner.presignPutObject(presignRequest);
                Map<String, String> headers = extractClientHeaders(presigned.signedHeaders());
                boolean hasContentType = headers.keySet().stream()
                        .anyMatch("content-type"::equalsIgnoreCase);
                if (!hasContentType) {
                    headers.put("Content-Type", request.contentType());
                }
                return new UploadPlan(
                        UploadMode.PUT,
                        presigned.url().toString(),
                        "PUT",
                        headers,
                        null,
                        presigned.expiration());
            }

            CreateMultipartUploadRequest.Builder createBuilder = CreateMultipartUploadRequest.builder()
                    .bucket(request.objectKey().bucket())
                    .key(request.objectKey().key())
                    .contentType(request.contentType());
            if (!request.metadata().isEmpty()) {
                createBuilder.metadata(request.metadata());
            }
            CreateMultipartUploadResponse created = s3Client.createMultipartUpload(createBuilder.build());
            Instant expiresAt = Instant.now().plus(request.expiresIn());
            return new UploadPlan(
                    UploadMode.MULTIPART,
                    null,
                    "PUT",
                    Collections.emptyMap(),
                    created.uploadId(),
                    expiresAt);
        } catch (ObjectStorageException ex) {
            throw ex;
        } catch (SdkException ex) {
            throw translateException("createUploadPlan", ex);
        }
    }

    @Override
    public UploadPartPlan createUploadPartPlan(UploadPartRequest request) {
        if (request == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "request must not be null");
        }
        if (request.partNumber() > MAX_PART_COUNT) {
            throw new ObjectStorageException(ObjectStorageErrorCode.PART_INVALID, "partNumber exceeds maxPartCount");
        }
        try {
            software.amazon.awssdk.services.s3.model.UploadPartRequest s3PartRequest =
                    software.amazon.awssdk.services.s3.model.UploadPartRequest.builder()
                            .bucket(request.objectKey().bucket())
                            .key(request.objectKey().key())
                            .uploadId(request.providerUploadId())
                            .partNumber(request.partNumber())
                            .build();
            UploadPartPresignRequest presignRequest = UploadPartPresignRequest.builder()
                    .signatureDuration(request.expiresIn())
                    .uploadPartRequest(s3PartRequest)
                    .build();
            PresignedUploadPartRequest presigned = s3Presigner.presignUploadPart(presignRequest);
            return new UploadPartPlan(
                    request.partNumber(),
                    presigned.url().toString(),
                    "PUT",
                    extractClientHeaders(presigned.signedHeaders()),
                    presigned.expiration());
        } catch (SdkException ex) {
            throw translateException("createUploadPartPlan", ex);
        }
    }

    @Override
    public StorageObjectMetadata headObject(ObjectKey key) {
        if (key == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "key must not be null");
        }
        try {
            HeadObjectResponse response = s3Client.headObject(HeadObjectRequest.builder()
                    .bucket(key.bucket())
                    .key(key.key())
                    .build());
            String etag = stripQuotes(response.eTag());
            String checksum = response.checksumSHA256() != null ? response.checksumSHA256() : etag;
            return new StorageObjectMetadata(
                    key,
                    response.contentLength() == null ? 0L : response.contentLength(),
                    response.contentType() == null ? "application/octet-stream" : response.contentType(),
                    etag,
                    checksum,
                    response.lastModified(),
                    response.metadata());
        } catch (NoSuchKeyException ex) {
            throw new ObjectStorageException(
                    ObjectStorageErrorCode.OBJECT_NOT_FOUND,
                    "Object not found: " + key.bucket() + "/" + key.key(),
                    ex);
        } catch (SdkException ex) {
            throw translateException("headObject", ex);
        }
    }

    @Override
    public byte[] readRange(ObjectKey key, long offset, int length) {
        if (key == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "key must not be null");
        }
        if (offset < 0L) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "offset must not be negative");
        }
        if (length <= 0) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "length must be positive");
        }
        long end = offset + (long) length - 1L;
        String rangeHeader = "bytes=" + offset + "-" + end;
        try {
            ResponseBytes<GetObjectResponse> response = s3Client.getObjectAsBytes(GetObjectRequest.builder()
                    .bucket(key.bucket())
                    .key(key.key())
                    .range(rangeHeader)
                    .build());
            return response.asByteArray();
        } catch (NoSuchKeyException ex) {
            throw new ObjectStorageException(
                    ObjectStorageErrorCode.OBJECT_NOT_FOUND,
                    "Object not found: " + key.bucket() + "/" + key.key(),
                    ex);
        } catch (S3Exception ex) {
            if (isInvalidRange(ex)) {
                return new byte[0];
            }
            throw translateException("readRange", ex);
        } catch (SdkException ex) {
            throw translateException("readRange", ex);
        }
    }

    @Override
    public void putObject(ObjectKey key, byte[] content, String contentType, Map<String, String> metadata) {
        if (key == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "key must not be null");
        }
        byte[] payload = content == null ? new byte[0] : content;
        String effectiveContentType = (contentType == null || contentType.isBlank())
                ? "application/octet-stream"
                : contentType.trim();
        try {
            PutObjectRequest.Builder builder = PutObjectRequest.builder()
                    .bucket(key.bucket())
                    .key(key.key())
                    .contentType(effectiveContentType)
                    .contentLength((long) payload.length);
            if (metadata != null && !metadata.isEmpty()) {
                builder.metadata(metadata);
            }
            s3Client.putObject(builder.build(), RequestBody.fromBytes(payload));
        } catch (SdkException ex) {
            throw translateException("putObject", ex);
        }
    }

    @Override
    public void completeMultipartUpload(CompleteUploadRequest request) {
        if (request == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "request must not be null");
        }
        List<CompletedPart> sorted = new ArrayList<>(request.parts());
        sorted.sort(Comparator.comparingInt(CompletedPart::partNumber));
        Set<Integer> seen = new HashSet<>();
        List<software.amazon.awssdk.services.s3.model.CompletedPart> s3Parts = new ArrayList<>(sorted.size());
        for (CompletedPart part : sorted) {
            if (!seen.add(part.partNumber())) {
                throw new ObjectStorageException(
                        ObjectStorageErrorCode.PART_INVALID,
                        "Duplicate partNumber in completeMultipartUpload: " + part.partNumber());
            }
            s3Parts.add(software.amazon.awssdk.services.s3.model.CompletedPart.builder()
                    .partNumber(part.partNumber())
                    .eTag(quoteEtag(part.etag()))
                    .build());
        }
        try {
            s3Client.completeMultipartUpload(CompleteMultipartUploadRequest.builder()
                    .bucket(request.objectKey().bucket())
                    .key(request.objectKey().key())
                    .uploadId(request.providerUploadId())
                    .multipartUpload(CompletedMultipartUpload.builder().parts(s3Parts).build())
                    .build());
        } catch (SdkException ex) {
            throw translateException("completeMultipartUpload", ex);
        }
    }

    @Override
    public void abortMultipartUpload(AbortUploadRequest request) {
        if (request == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "request must not be null");
        }
        try {
            s3Client.abortMultipartUpload(AbortMultipartUploadRequest.builder()
                    .bucket(request.objectKey().bucket())
                    .key(request.objectKey().key())
                    .uploadId(request.providerUploadId())
                    .build());
        } catch (S3Exception ex) {
            if (isNoSuchUpload(ex) || ex.statusCode() == 404) {
                return;
            }
            throw translateException("abortMultipartUpload", ex);
        } catch (SdkException ex) {
            throw translateException("abortMultipartUpload", ex);
        }
    }

    @Override
    public DownloadGrant createDownloadGrant(DownloadRequest request) {
        if (request == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "request must not be null");
        }
        headObject(request.objectKey());
        try {
            GetObjectRequest.Builder getBuilder = GetObjectRequest.builder()
                    .bucket(request.objectKey().bucket())
                    .key(request.objectKey().key());
            if (request.responseContentType() != null) {
                getBuilder.responseContentType(request.responseContentType());
            }
            if (request.responseContentDisposition() != null) {
                getBuilder.responseContentDisposition(request.responseContentDisposition());
            }
            GetObjectPresignRequest presignRequest = GetObjectPresignRequest.builder()
                    .signatureDuration(request.expiresIn())
                    .getObjectRequest(getBuilder.build())
                    .build();
            PresignedGetObjectRequest presigned = s3Presigner.presignGetObject(presignRequest);
            Map<String, String> headers = extractClientHeaders(presigned.signedHeaders());
            return new DownloadGrant(presigned.url().toString(), headers, presigned.expiration());
        } catch (SdkException ex) {
            throw translateException("createDownloadGrant", ex);
        }
    }

    @Override
    public void deleteObject(ObjectKey key) {
        if (key == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "key must not be null");
        }
        try {
            s3Client.deleteObject(DeleteObjectRequest.builder()
                    .bucket(key.bucket())
                    .key(key.key())
                    .build());
        } catch (NoSuchKeyException ignored) {
            // 幂等删除：目标对象已不存在时视为成功。
        } catch (S3Exception ex) {
            if (ex.statusCode() == 404) {
                return;
            }
            throw translateException("deleteObject", ex);
        } catch (SdkException ex) {
            throw translateException("deleteObject", ex);
        }
    }

    @Override
    public void copyObject(CopyObjectRequest request) {
        if (request == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "request must not be null");
        }
        StorageObjectMetadata sourceMeta = headObject(request.sourceKey());
        try {
            software.amazon.awssdk.services.s3.model.CopyObjectRequest.Builder copyBuilder =
                    software.amazon.awssdk.services.s3.model.CopyObjectRequest.builder()
                            .sourceBucket(request.sourceKey().bucket())
                            .sourceKey(request.sourceKey().key())
                            .destinationBucket(request.targetKey().bucket())
                            .destinationKey(request.targetKey().key());
            if (request.contentType() != null || request.metadata() != null) {
                copyBuilder.metadataDirective(MetadataDirective.REPLACE);
                copyBuilder.contentType(request.contentType() != null ? request.contentType() : sourceMeta.contentType());
                copyBuilder.metadata(request.metadata() != null ? request.metadata() : sourceMeta.userMetadata());
            }
            s3Client.copyObject(copyBuilder.build());
        } catch (SdkException ex) {
            throw translateException("copyObject", ex);
        }
    }

    @Override
    public void ensureBucketExists(String bucket) {
        if (bucket == null || bucket.isBlank()) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "bucket must not be blank");
        }
        String normalized = bucket.trim();
        try {
            s3Client.headBucket(HeadBucketRequest.builder().bucket(normalized).build());
            return;
        } catch (S3Exception ex) {
            if (!isBucketNotFound(ex)) {
                throw translateException("headBucket", ex);
            }
        } catch (SdkException ex) {
            throw translateException("headBucket", ex);
        }

        try {
            s3Client.createBucket(CreateBucketRequest.builder().bucket(normalized).build());
            CommonLoggers.POSTDEPOT.info("event=s3_bucket_created profile={} bucket={}", profile, normalized);
        } catch (S3Exception ex) {
            if (isBucketAlreadyExists(ex)) {
                return;
            }
            throw translateException("createBucket", ex);
        } catch (SdkException ex) {
            throw translateException("createBucket", ex);
        }
    }

    @Override
    public ObjectStorageHealthStatus healthCheck() {
        Instant now = Instant.now();
        try {
            if (defaultBucket != null) {
                s3Client.headBucket(HeadBucketRequest.builder().bucket(defaultBucket).build());
                return new ObjectStorageHealthStatus(true, profile, PROVIDER_ID, "Bucket reachable: " + defaultBucket, now);
            }
            s3Client.listBuckets();
            return new ObjectStorageHealthStatus(true, profile, PROVIDER_ID, "S3 endpoint reachable", now);
        } catch (RuntimeException ex) {
            CommonLoggers.POSTDEPOT.warn("S3 health check failed for profile={}", profile, ex);
            return new ObjectStorageHealthStatus(
                    false,
                    profile,
                    PROVIDER_ID,
                    "S3 health check failed (" + ex.getClass().getSimpleName() + ")",
                    now);
        }
    }

    @Override
    public void close() {
        try {
            s3Presigner.close();
        } finally {
            s3Client.close();
        }
    }

    private static Map<String, String> extractClientHeaders(Map<String, List<String>> signedHeaders) {
        Map<String, String> result = new LinkedHashMap<>();
        if (signedHeaders == null || signedHeaders.isEmpty()) {
            return result;
        }
        for (Map.Entry<String, List<String>> entry : signedHeaders.entrySet()) {
            String headerName = entry.getKey();
            if (headerName == null || "host".equalsIgnoreCase(headerName)) {
                continue;
            }
            List<String> values = entry.getValue();
            if (values != null && !values.isEmpty()) {
                result.put(headerName, String.join(",", values));
            }
        }
        return result;
    }

    private static ObjectStorageException translateException(String operation, SdkException ex) {
        if (ex instanceof S3Exception s3Ex) {
            String awsCode = s3Ex.awsErrorDetails() == null ? null : s3Ex.awsErrorDetails().errorCode();
            int status = s3Ex.statusCode();
            if (isNoSuchUpload(s3Ex)) {
                return new ObjectStorageException(
                        ObjectStorageErrorCode.UPLOAD_SESSION_NOT_FOUND,
                        "S3 " + operation + " failed: multipart upload session not found",
                        s3Ex);
            }
            if (status == 404 || "NoSuchKey".equalsIgnoreCase(awsCode) || "NotFound".equalsIgnoreCase(awsCode)) {
                return new ObjectStorageException(
                        ObjectStorageErrorCode.OBJECT_NOT_FOUND,
                        "S3 " + operation + " failed: object not found",
                        s3Ex);
            }
            if (isPartError(awsCode)) {
                return new ObjectStorageException(
                        ObjectStorageErrorCode.PART_INVALID,
                        "S3 " + operation + " failed: invalid multipart part (" + awsCode + ")",
                        s3Ex);
            }
            if ("BadDigest".equalsIgnoreCase(awsCode) || "InvalidDigest".equalsIgnoreCase(awsCode)) {
                return new ObjectStorageException(
                        ObjectStorageErrorCode.CHECKSUM_MISMATCH,
                        "S3 " + operation + " failed: checksum mismatch",
                        s3Ex);
            }
            return new ObjectStorageException(
                    ObjectStorageErrorCode.IO_ERROR,
                    "S3 " + operation + " failed (status=" + status + ", code=" + awsCode + ")",
                    s3Ex);
        }
        return new ObjectStorageException(
                ObjectStorageErrorCode.IO_ERROR,
                "S3 " + operation + " failed (" + ex.getClass().getSimpleName() + ")",
                ex);
    }

    private static boolean isNoSuchUpload(S3Exception ex) {
        String code = ex.awsErrorDetails() == null ? null : ex.awsErrorDetails().errorCode();
        return "NoSuchUpload".equalsIgnoreCase(code);
    }

    private static boolean isBucketNotFound(S3Exception ex) {
        if (ex.statusCode() == 404) {
            return true;
        }
        String code = ex.awsErrorDetails() == null ? null : ex.awsErrorDetails().errorCode();
        return "NoSuchBucket".equalsIgnoreCase(code) || "NotFound".equalsIgnoreCase(code);
    }

    private static boolean isBucketAlreadyExists(S3Exception ex) {
        if (ex.statusCode() == 409) {
            return true;
        }
        String code = ex.awsErrorDetails() == null ? null : ex.awsErrorDetails().errorCode();
        return "BucketAlreadyOwnedByYou".equalsIgnoreCase(code)
                || "BucketAlreadyExists".equalsIgnoreCase(code);
    }

    private static boolean isInvalidRange(S3Exception ex) {
        if (ex.statusCode() == 416) {
            return true;
        }
        String code = ex.awsErrorDetails() == null ? null : ex.awsErrorDetails().errorCode();
        return "InvalidRange".equalsIgnoreCase(code);
    }

    private static boolean isPartError(String awsCode) {
        if (awsCode == null) {
            return false;
        }
        String lower = awsCode.toLowerCase(Locale.ROOT);
        return lower.equals("invalidpart")
                || lower.equals("invalidpartorder")
                || lower.equals("entitytoosmall");
    }

    private static String stripQuotes(String etag) {
        if (etag == null) {
            return null;
        }
        String trimmed = etag.trim();
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return trimmed.substring(1, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String quoteEtag(String etag) {
        String stripped = stripQuotes(etag);
        return "\"" + stripped + "\"";
    }
}
