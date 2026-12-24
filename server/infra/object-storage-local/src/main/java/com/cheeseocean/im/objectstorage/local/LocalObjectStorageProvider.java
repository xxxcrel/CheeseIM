package com.cheeseocean.im.objectstorage.local;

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
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * 本地文件系统对象存储适配器，仅用于 {@code all-in-one} 本地联调与自动化契约测试。
 *
 * <p>目录结构：
 * <ul>
 *   <li>{@code objects/{bucket}/{key}}：物理对象字节文件（原子落盘）</li>
 *   <li>{@code meta/{bucket}/{key}.json}：对象侧边元数据（contentType、etag、checksum、userMetadata）</li>
 *   <li>{@code multipart/{uploadId}/session.json} 与 {@code part-{n}}：分片上传暂存区</li>
 * </ul>
 * 所有路径解析均强制校验边界防止路径穿越。</p>
 *
 * @author xxxcrel
 */
public class LocalObjectStorageProvider implements ObjectStorageProvider {

    public static final String PROVIDER_ID = "local";
    private static final long MIN_PART_SIZE_BYTES = 1L;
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
    private final Path rootDir;
    private final Path objectsDir;
    private final Path metaDir;
    private final Path multipartDir;
    private final String transferBaseUrl;
    private final LocalTransferTokenSigner tokenSigner;
    private final ObjectMapper objectMapper;

    public LocalObjectStorageProvider(
            String profile,
            Path rootDir,
            String transferBaseUrl,
            String transferTokenSecret,
            ObjectMapper objectMapper) {
        if (profile == null || profile.isBlank()) {
            throw new IllegalStateException("profile must not be blank");
        }
        if (rootDir == null) {
            throw new IllegalStateException("rootDir must not be null for local object storage");
        }
        this.profile = profile.trim();
        this.rootDir = rootDir.toAbsolutePath().normalize();
        this.objectsDir = this.rootDir.resolve("objects").normalize();
        this.metaDir = this.rootDir.resolve("meta").normalize();
        this.multipartDir = this.rootDir.resolve("multipart").normalize();
        String base = (transferBaseUrl == null || transferBaseUrl.isBlank())
                ? "/api/im/media/local-transfer"
                : transferBaseUrl.trim();
        this.transferBaseUrl = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
        this.tokenSigner = new LocalTransferTokenSigner(transferTokenSecret, this.objectMapper);
        initializeDirectories();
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
        Instant expiresAt = Instant.now().plus(request.expiresIn());
        if (request.uploadMode() == UploadMode.PUT) {
            LocalTransferClaims claims = new LocalTransferClaims(
                    LocalTransferOperation.PUT.getCode(),
                    request.objectKey().bucket(),
                    request.objectKey().key(),
                    null,
                    null,
                    request.contentType(),
                    null,
                    request.metadata(),
                    expiresAt.toEpochMilli());
            String token = tokenSigner.sign(claims);
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("Content-Type", request.contentType());
            return new UploadPlan(
                    UploadMode.PUT,
                    buildTransferUrl(token),
                    "PUT",
                    headers,
                    null,
                    expiresAt);
        }

        String uploadId = "lmu_" + UUID.randomUUID().toString().replace("-", "");
        Path sessionDir = resolveMultipartDir(uploadId);
        try {
            Files.createDirectories(sessionDir);
            MultipartSessionRecord session = new MultipartSessionRecord(
                    uploadId,
                    request.objectKey().bucket(),
                    request.objectKey().key(),
                    request.contentType(),
                    request.expectedSizeBytes(),
                    request.expectedChecksum(),
                    request.metadata(),
                    expiresAt.toEpochMilli());
            writeJsonAtomically(sessionDir.resolve("session.json"), session);
        } catch (IOException ex) {
            throw new ObjectStorageException(ObjectStorageErrorCode.IO_ERROR, "Failed to initialize multipart upload", ex);
        }
        return new UploadPlan(
                UploadMode.MULTIPART,
                null,
                "PUT",
                Collections.emptyMap(),
                uploadId,
                expiresAt);
    }

    @Override
    public UploadPartPlan createUploadPartPlan(UploadPartRequest request) {
        if (request == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "request must not be null");
        }
        if (request.partNumber() > MAX_PART_COUNT) {
            throw new ObjectStorageException(ObjectStorageErrorCode.PART_INVALID, "partNumber exceeds maxPartCount");
        }
        MultipartSessionRecord session = loadMultipartSession(request.providerUploadId(), request.objectKey());
        Instant expiresAt = Instant.now().plus(request.expiresIn());
        LocalTransferClaims claims = new LocalTransferClaims(
                LocalTransferOperation.PUT_PART.getCode(),
                session.bucket(),
                session.key(),
                session.uploadId(),
                request.partNumber(),
                session.contentType(),
                null,
                Collections.emptyMap(),
                expiresAt.toEpochMilli());
        String token = tokenSigner.sign(claims);
        return new UploadPartPlan(
                request.partNumber(),
                buildTransferUrl(token),
                "PUT",
                Collections.emptyMap(),
                expiresAt);
    }

    @Override
    public StorageObjectMetadata headObject(ObjectKey key) {
        if (key == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "key must not be null");
        }
        Path dataPath = resolveObjectPath(key);
        if (!Files.isRegularFile(dataPath)) {
            throw new ObjectStorageException(
                    ObjectStorageErrorCode.OBJECT_NOT_FOUND,
                    "Object not found: " + key.bucket() + "/" + key.key());
        }
        try {
            long size = Files.size(dataPath);
            Instant lastModified = Files.getLastModifiedTime(dataPath).toInstant();
            SidecarMetadata sidecar = readSidecarOrNull(key);
            if (sidecar != null) {
                return new StorageObjectMetadata(
                        key,
                        size,
                        sidecar.contentType(),
                        sidecar.etag(),
                        sidecar.checksum(),
                        lastModified,
                        sidecar.userMetadata());
            }
            String sha256 = sha256OfFile(dataPath);
            return new StorageObjectMetadata(
                    key,
                    size,
                    "application/octet-stream",
                    sha256,
                    sha256,
                    lastModified,
                    Collections.emptyMap());
        } catch (IOException ex) {
            throw new ObjectStorageException(ObjectStorageErrorCode.IO_ERROR, "Failed to read object metadata", ex);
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
        Path dataPath = resolveObjectPath(key);
        if (!Files.isRegularFile(dataPath)) {
            throw new ObjectStorageException(
                    ObjectStorageErrorCode.OBJECT_NOT_FOUND,
                    "Object not found: " + key.bucket() + "/" + key.key());
        }
        try (FileChannel channel = FileChannel.open(dataPath, StandardOpenOption.READ)) {
            long fileSize = channel.size();
            if (offset >= fileSize) {
                return new byte[0];
            }
            int toRead = (int) Math.min((long) length, fileSize - offset);
            ByteBuffer buffer = ByteBuffer.allocate(toRead);
            long pos = offset;
            while (buffer.hasRemaining()) {
                int read = channel.read(buffer, pos);
                if (read < 0) {
                    break;
                }
                pos += read;
            }
            buffer.flip();
            byte[] result = new byte[buffer.remaining()];
            buffer.get(result);
            return result;
        } catch (IOException ex) {
            throw new ObjectStorageException(ObjectStorageErrorCode.IO_ERROR, "Failed to read object byte range", ex);
        }
    }

    @Override
    public void completeMultipartUpload(CompleteUploadRequest request) {
        if (request == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "request must not be null");
        }
        MultipartSessionRecord session = loadMultipartSession(request.providerUploadId(), request.objectKey());
        Path sessionDir = resolveMultipartDir(session.uploadId());

        List<CompletedPart> sortedParts = new ArrayList<>(request.parts());
        sortedParts.sort(Comparator.comparingInt(CompletedPart::partNumber));
        Set<Integer> seen = new HashSet<>();
        for (CompletedPart part : sortedParts) {
            if (!seen.add(part.partNumber())) {
                throw new ObjectStorageException(
                        ObjectStorageErrorCode.PART_INVALID,
                        "Duplicate partNumber in complete request: " + part.partNumber());
            }
        }

        Path targetPath = resolveObjectPath(request.objectKey());
        Path tempFile = null;
        try {
            Files.createDirectories(targetPath.getParent());
            tempFile = Files.createTempFile(targetPath.getParent(), ".complete-", ".tmp");
            MessageDigest fullDigest = newSha256();
            try (OutputStream out = Files.newOutputStream(tempFile, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                byte[] buf = new byte[8192];
                for (CompletedPart part : sortedParts) {
                    Path partFile = sessionDir.resolve("part-" + part.partNumber());
                    if (!Files.isRegularFile(partFile)) {
                        throw new ObjectStorageException(
                                ObjectStorageErrorCode.PART_INVALID,
                                "Uploaded part not found: partNumber=" + part.partNumber());
                    }
                    MessageDigest partDigest = newSha256();
                    try (InputStream in = Files.newInputStream(partFile)) {
                        int n;
                        while ((n = in.read(buf)) >= 0) {
                            out.write(buf, 0, n);
                            partDigest.update(buf, 0, n);
                            fullDigest.update(buf, 0, n);
                        }
                    }
                    String actualPartEtag = HexFormat.of().formatHex(partDigest.digest());
                    if (!normalizeEtag(part.etag()).equalsIgnoreCase(actualPartEtag)) {
                        throw new ObjectStorageException(
                                ObjectStorageErrorCode.PART_INVALID,
                                "Part ETag mismatch for partNumber=" + part.partNumber());
                    }
                }
            }
            String fullSha256 = HexFormat.of().formatHex(fullDigest.digest());
            if (session.expectedChecksum() != null && !session.expectedChecksum().isBlank()
                    && !session.expectedChecksum().trim().equalsIgnoreCase(fullSha256)) {
                throw new ObjectStorageException(
                        ObjectStorageErrorCode.CHECKSUM_MISMATCH,
                        "Assembled object checksum mismatch");
            }
            moveAtomically(tempFile, targetPath);
            tempFile = null;
            writeSidecar(request.objectKey(), new SidecarMetadata(
                    session.contentType(),
                    fullSha256,
                    fullSha256,
                    session.metadata()));
            deleteDirectoryQuietly(sessionDir);
        } catch (ObjectStorageException ex) {
            deleteQuietly(tempFile);
            throw ex;
        } catch (IOException ex) {
            deleteQuietly(tempFile);
            throw new ObjectStorageException(ObjectStorageErrorCode.IO_ERROR, "Failed to complete multipart upload", ex);
        }
    }

    @Override
    public void abortMultipartUpload(AbortUploadRequest request) {
        if (request == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "request must not be null");
        }
        Path sessionDir = resolveMultipartDir(request.providerUploadId());
        deleteDirectoryQuietly(sessionDir);
    }

    @Override
    public DownloadGrant createDownloadGrant(DownloadRequest request) {
        if (request == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "request must not be null");
        }
        StorageObjectMetadata metadata = headObject(request.objectKey());
        Instant expiresAt = Instant.now().plus(request.expiresIn());
        String effectiveContentType = request.responseContentType() != null
                ? request.responseContentType()
                : metadata.contentType();
        LocalTransferClaims claims = new LocalTransferClaims(
                LocalTransferOperation.GET.getCode(),
                request.objectKey().bucket(),
                request.objectKey().key(),
                null,
                null,
                effectiveContentType,
                request.responseContentDisposition(),
                Collections.emptyMap(),
                expiresAt.toEpochMilli());
        String token = tokenSigner.sign(claims);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-Content-Type-Options", "nosniff");
        return new DownloadGrant(buildTransferUrl(token), headers, expiresAt);
    }

    @Override
    public void deleteObject(ObjectKey key) {
        if (key == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "key must not be null");
        }
        try {
            Files.deleteIfExists(resolveObjectPath(key));
            Files.deleteIfExists(resolveMetaPath(key));
        } catch (IOException ex) {
            throw new ObjectStorageException(ObjectStorageErrorCode.IO_ERROR, "Failed to delete local object", ex);
        }
    }

    @Override
    public void copyObject(CopyObjectRequest request) {
        if (request == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "request must not be null");
        }
        StorageObjectMetadata sourceMeta = headObject(request.sourceKey());
        Path sourcePath = resolveObjectPath(request.sourceKey());
        Path targetPath = resolveObjectPath(request.targetKey());
        Path tempFile = null;
        try {
            Files.createDirectories(targetPath.getParent());
            tempFile = Files.createTempFile(targetPath.getParent(), ".copy-", ".tmp");
            Files.copy(sourcePath, tempFile, StandardCopyOption.REPLACE_EXISTING);
            moveAtomically(tempFile, targetPath);
            tempFile = null;
            String targetContentType = request.contentType() != null
                    ? request.contentType()
                    : sourceMeta.contentType();
            Map<String, String> targetMetadata = request.metadata() != null
                    ? request.metadata()
                    : sourceMeta.userMetadata();
            writeSidecar(request.targetKey(), new SidecarMetadata(
                    targetContentType,
                    sourceMeta.etag(),
                    sourceMeta.checksum(),
                    targetMetadata));
        } catch (IOException ex) {
            deleteQuietly(tempFile);
            throw new ObjectStorageException(ObjectStorageErrorCode.IO_ERROR, "Failed to copy local object", ex);
        }
    }

    @Override
    public void ensureBucketExists(String bucket) {
        if (bucket == null || bucket.isBlank()) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "bucket must not be blank");
        }
        String normalized = bucket.trim();
        Path bucketObjectsDir = objectsDir.resolve(normalized).normalize();
        Path bucketMetaDir = metaDir.resolve(normalized).normalize();
        if (!bucketObjectsDir.startsWith(objectsDir)
                || bucketObjectsDir.equals(objectsDir)
                || !bucketMetaDir.startsWith(metaDir)
                || bucketMetaDir.equals(metaDir)) {
            throw new ObjectStorageException(
                    ObjectStorageErrorCode.INVALID_ARGUMENT,
                    "Bucket path escapes storage root: " + bucket);
        }
        try {
            Files.createDirectories(bucketObjectsDir);
            Files.createDirectories(bucketMetaDir);
        } catch (IOException ex) {
            throw new ObjectStorageException(
                    ObjectStorageErrorCode.IO_ERROR,
                    "Failed to initialize local bucket directory: " + normalized,
                    ex);
        }
    }

    @Override
    public ObjectStorageHealthStatus healthCheck() {
        Instant now = Instant.now();
        boolean healthy = Files.isDirectory(rootDir) && Files.isWritable(rootDir);
        String detail = healthy
                ? "Local storage root writable: " + rootDir
                : "Local storage root missing or not writable: " + rootDir;
        return new ObjectStorageHealthStatus(healthy, profile, PROVIDER_ID, detail, now);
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
        Map<String, String> effectiveMetadata = metadata == null ? Collections.emptyMap() : new LinkedHashMap<>(metadata);
        writeObjectBytes(key, payload, effectiveContentType, effectiveMetadata);
    }

    /**
     * 执行本地单次上传（由本地开发流式传输端点与契约测试调用），返回对象 SHA-256 ETag。
     */
    public String executePut(String transferToken, byte[] content) {
        LocalTransferClaims claims = tokenSigner.verify(transferToken, LocalTransferOperation.PUT);
        byte[] payload = content == null ? new byte[0] : content;
        ObjectKey key = new ObjectKey(claims.bucket(), claims.key());
        return writeObjectBytes(key, payload, claims.contentType(), claims.userMetadata());
    }

    private String writeObjectBytes(ObjectKey key, byte[] payload, String contentType, Map<String, String> userMetadata) {
        Path targetPath = resolveObjectPath(key);
        Path tempFile = null;
        try {
            Files.createDirectories(targetPath.getParent());
            tempFile = Files.createTempFile(targetPath.getParent(), ".put-", ".tmp");
            Files.write(tempFile, payload, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            moveAtomically(tempFile, targetPath);
            tempFile = null;
            String sha256 = HexFormat.of().formatHex(newSha256().digest(payload));
            writeSidecar(key, new SidecarMetadata(
                    contentType,
                    sha256,
                    sha256,
                    userMetadata));
            return sha256;
        } catch (IOException ex) {
            deleteQuietly(tempFile);
            throw new ObjectStorageException(ObjectStorageErrorCode.IO_ERROR, "Failed to write local object", ex);
        }
    }

    /**
     * 执行本地分片上传（由本地开发流式传输端点与契约测试调用），返回分片 SHA-256 ETag。
     */
    public String executePutPart(String transferToken, byte[] content) {
        LocalTransferClaims claims = tokenSigner.verify(transferToken, LocalTransferOperation.PUT_PART);
        if (claims.partNumber() == null || claims.partNumber() <= 0) {
            throw new ObjectStorageException(ObjectStorageErrorCode.PART_INVALID, "Missing partNumber in transfer token");
        }
        ObjectKey key = new ObjectKey(claims.bucket(), claims.key());
        MultipartSessionRecord session = loadMultipartSession(claims.providerUploadId(), key);
        byte[] payload = content == null ? new byte[0] : content;
        Path sessionDir = resolveMultipartDir(session.uploadId());
        Path partPath = sessionDir.resolve("part-" + claims.partNumber());
        Path tempFile = null;
        try {
            tempFile = Files.createTempFile(sessionDir, ".part-", ".tmp");
            Files.write(tempFile, payload, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            moveAtomically(tempFile, partPath);
            tempFile = null;
            return HexFormat.of().formatHex(newSha256().digest(payload));
        } catch (IOException ex) {
            deleteQuietly(tempFile);
            throw new ObjectStorageException(ObjectStorageErrorCode.IO_ERROR, "Failed to write multipart chunk", ex);
        }
    }

    /**
     * 执行本地下载（由本地开发流式传输端点与契约测试调用），返回对象字节与响应头元数据。
     */
    public LocalDownloadPayload executeGet(String transferToken) {
        LocalTransferClaims claims = tokenSigner.verify(transferToken, LocalTransferOperation.GET);
        ObjectKey key = new ObjectKey(claims.bucket(), claims.key());
        Path dataPath = resolveObjectPath(key);
        if (!Files.isRegularFile(dataPath)) {
            throw new ObjectStorageException(
                    ObjectStorageErrorCode.OBJECT_NOT_FOUND,
                    "Object not found: " + key.bucket() + "/" + key.key());
        }
        try {
            byte[] bytes = Files.readAllBytes(dataPath);
            return new LocalDownloadPayload(bytes, claims.contentType(), claims.contentDisposition());
        } catch (IOException ex) {
            throw new ObjectStorageException(ObjectStorageErrorCode.IO_ERROR, "Failed to read local object", ex);
        }
    }

    /**
     * 从本地传输 URL 中提取末尾签名令牌（供契约测试与客户端封装解析）。
     */
    public static String extractTokenFromUrl(String transferUrl) {
        if (transferUrl == null || transferUrl.isBlank()) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_TOKEN, "transferUrl must not be blank");
        }
        int slash = transferUrl.lastIndexOf('/');
        if (slash < 0 || slash == transferUrl.length() - 1) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_TOKEN, "Cannot extract token from transferUrl");
        }
        return transferUrl.substring(slash + 1);
    }

    private void initializeDirectories() {
        try {
            Files.createDirectories(objectsDir);
            Files.createDirectories(metaDir);
            Files.createDirectories(multipartDir);
        } catch (IOException ex) {
            throw new ObjectStorageException(
                    ObjectStorageErrorCode.IO_ERROR,
                    "Failed to initialize local object storage root: " + rootDir,
                    ex);
        }
    }

    private MultipartSessionRecord loadMultipartSession(String uploadId, ObjectKey expectedKey) {
        Path sessionFile = resolveMultipartDir(uploadId).resolve("session.json");
        if (!Files.isRegularFile(sessionFile)) {
            throw new ObjectStorageException(
                    ObjectStorageErrorCode.UPLOAD_SESSION_NOT_FOUND,
                    "Multipart upload session not found: " + uploadId);
        }
        MultipartSessionRecord session;
        try {
            session = objectMapper.readValue(sessionFile.toFile(), MultipartSessionRecord.class);
        } catch (IOException ex) {
            throw new ObjectStorageException(ObjectStorageErrorCode.IO_ERROR, "Failed to read multipart session", ex);
        }
        if (expectedKey != null && (!expectedKey.bucket().equals(session.bucket()) || !expectedKey.key().equals(session.key()))) {
            throw new ObjectStorageException(
                    ObjectStorageErrorCode.UPLOAD_SESSION_NOT_FOUND,
                    "Multipart upload session key mismatch: " + uploadId);
        }
        if (System.currentTimeMillis() > session.expiresAtMs()) {
            throw new ObjectStorageException(
                    ObjectStorageErrorCode.UPLOAD_SESSION_NOT_FOUND,
                    "Multipart upload session expired: " + uploadId);
        }
        return session;
    }

    private Path resolveObjectPath(ObjectKey key) {
        Path resolved = objectsDir.resolve(key.bucket()).resolve(key.key()).normalize();
        if (!resolved.startsWith(objectsDir)) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "Object path escapes storage root");
        }
        return resolved;
    }

    private Path resolveMetaPath(ObjectKey key) {
        Path resolved = metaDir.resolve(key.bucket()).resolve(key.key() + ".json").normalize();
        if (!resolved.startsWith(metaDir)) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "Metadata path escapes storage root");
        }
        return resolved;
    }

    private Path resolveMultipartDir(String uploadId) {
        if (uploadId == null || uploadId.isBlank()
                || uploadId.contains("/") || uploadId.contains("\\") || uploadId.contains("..")) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "Invalid providerUploadId");
        }
        Path resolved = multipartDir.resolve(uploadId.trim()).normalize();
        if (!resolved.startsWith(multipartDir)) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "Multipart path escapes storage root");
        }
        return resolved;
    }

    private void writeSidecar(ObjectKey key, SidecarMetadata metadata) throws IOException {
        Path metaPath = resolveMetaPath(key);
        writeJsonAtomically(metaPath, metadata);
    }

    private SidecarMetadata readSidecarOrNull(ObjectKey key) throws IOException {
        Path metaPath = resolveMetaPath(key);
        if (!Files.isRegularFile(metaPath)) {
            return null;
        }
        return objectMapper.readValue(metaPath.toFile(), SidecarMetadata.class);
    }

    private void writeJsonAtomically(Path target, Object value) throws IOException {
        Files.createDirectories(target.getParent());
        Path tempFile = Files.createTempFile(target.getParent(), ".json-", ".tmp");
        try {
            byte[] json = objectMapper.writeValueAsBytes(value);
            Files.write(tempFile, json, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            moveAtomically(tempFile, target);
        } catch (IOException ex) {
            deleteQuietly(tempFile);
            throw ex;
        }
    }

    private static void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private String buildTransferUrl(String token) {
        return transferBaseUrl + "/" + token;
    }

    private static String normalizeEtag(String etag) {
        String trimmed = etag.trim();
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return trimmed.substring(1, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }

    private static String sha256OfFile(Path path) throws IOException {
        MessageDigest digest = newSha256();
        byte[] buf = new byte[8192];
        try (InputStream in = Files.newInputStream(path)) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                digest.update(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException ex) {
            CommonLoggers.POSTDEPOT.warn("Failed to clean up temp file: {}", path, ex);
        }
    }

    private static void deleteDirectoryQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(LocalObjectStorageProvider::deleteQuietly);
        } catch (IOException ex) {
            CommonLoggers.POSTDEPOT.warn("Failed to clean up multipart directory: {}", dir, ex);
        }
    }

    /**
     * 本地下载载荷结果，包含字节流与受控响应头信息。
     */
    public record LocalDownloadPayload(
            byte[] content,
            String contentType,
            String contentDisposition
    ) {
    }

    private record SidecarMetadata(
            String contentType,
            String etag,
            String checksum,
            Map<String, String> userMetadata
    ) {
    }

    private record MultipartSessionRecord(
            String uploadId,
            String bucket,
            String key,
            String contentType,
            long expectedSizeBytes,
            String expectedChecksum,
            Map<String, String> metadata,
            long expiresAtMs
    ) {
    }
}
