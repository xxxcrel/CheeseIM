package com.cheeseocean.im.postdepot.service;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.media.MediaCompleteUploadResult;
import com.cheeseocean.im.common.api.media.MediaCompletedPartInput;
import com.cheeseocean.im.common.api.media.MediaCreateUploadCommand;
import com.cheeseocean.im.common.api.media.MediaDownloadGrantResult;
import com.cheeseocean.im.common.api.media.MediaObjectInfo;
import com.cheeseocean.im.common.api.media.MediaObjectStatus;
import com.cheeseocean.im.common.api.media.MediaService;
import com.cheeseocean.im.common.api.media.MediaType;
import com.cheeseocean.im.common.api.media.MediaUploadPartGrant;
import com.cheeseocean.im.common.api.media.MediaUploadPlanResult;
import com.cheeseocean.im.common.api.media.MediaUploadSessionStatus;
import com.cheeseocean.im.common.api.media.MediaVariantInfo;
import com.cheeseocean.im.common.api.media.MediaVariantStatus;
import com.cheeseocean.im.common.api.media.MediaVariantType;
import com.cheeseocean.im.common.core.business.model.MediaObject;
import com.cheeseocean.im.common.core.business.model.MediaUploadSession;
import com.cheeseocean.im.common.core.business.model.MediaVariant;
import com.cheeseocean.im.common.core.business.repository.MediaRepository;
import com.cheeseocean.im.common.core.business.transaction.PersistenceTransactionExecutor;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageCapabilities;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageErrorCode;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageException;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProperties;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProvider;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProviderProperties;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProviderRegistry;
import com.cheeseocean.im.common.core.objectstorage.UploadMode;
import com.cheeseocean.im.common.core.objectstorage.model.AbortUploadRequest;
import com.cheeseocean.im.common.core.objectstorage.model.CompleteUploadRequest;
import com.cheeseocean.im.common.core.objectstorage.model.CompletedPart;
import com.cheeseocean.im.common.core.objectstorage.model.DownloadGrant;
import com.cheeseocean.im.common.core.objectstorage.model.DownloadRequest;
import com.cheeseocean.im.common.core.objectstorage.model.ObjectKey;
import com.cheeseocean.im.common.core.objectstorage.model.StorageObjectMetadata;
import com.cheeseocean.im.common.core.objectstorage.model.UploadPartPlan;
import com.cheeseocean.im.common.core.objectstorage.model.UploadPartRequest;
import com.cheeseocean.im.common.core.objectstorage.model.UploadPlan;
import com.cheeseocean.im.common.core.objectstorage.model.UploadRequest;
import com.cheeseocean.im.common.core.objectstorage.token.AttachmentTokenSigner;
import com.cheeseocean.im.postdepot.config.MediaProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 媒体管理核心领域服务，通过 Dubbo 导出 {@link MediaService}。
 *
 * <p>严格遵守架构边界：不依赖具体对象存储 SDK、不使用 {@code @Transactional}（统一经
 * {@link PersistenceTransactionExecutor} 提交），对象存储与数据库间通过状态机保证最终一致。</p>
 *
 * @author xxxcrel
 */
@DubboService
@ConditionalOnProperty(prefix = "cheeseim.object-storage", name = "enabled", havingValue = "true")
public class MediaServiceImpl implements MediaService {

    private static final String DEFAULT_TENANT_ID = "default";
    private static final String DEFAULT_BUCKET_FALLBACK = "cheeseim-media";

    private final MediaRepository mediaRepository;
    private final PersistenceTransactionExecutor transactionExecutor;
    private final ObjectStorageProviderRegistry providerRegistry;
    private final ObjectStorageProperties objectStorageProperties;
    private final MediaProperties mediaProperties;
    private final MagicBytesDetector magicBytesDetector;
    private final AttachmentTokenSigner attachmentTokenSigner;
    private final MediaAccessAuthorizer accessAuthorizer;
    private final MediaTaskWorkerService taskWorkerService;
    private final MeterRegistry meterRegistry;

    @Autowired
    public MediaServiceImpl(
            MediaRepository mediaRepository,
            PersistenceTransactionExecutor transactionExecutor,
            ObjectStorageProviderRegistry providerRegistry,
            ObjectStorageProperties objectStorageProperties,
            MediaProperties mediaProperties,
            MagicBytesDetector magicBytesDetector,
            AttachmentTokenSigner attachmentTokenSigner,
            MediaAccessAuthorizer accessAuthorizer,
            ObjectProvider<MediaTaskWorkerService> taskWorkerServiceProvider,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this(
                mediaRepository,
                transactionExecutor,
                providerRegistry,
                objectStorageProperties,
                mediaProperties,
                magicBytesDetector,
                attachmentTokenSigner,
                accessAuthorizer,
                taskWorkerServiceProvider == null ? null : taskWorkerServiceProvider.getIfAvailable(),
                meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable());
    }

    public MediaServiceImpl(
            MediaRepository mediaRepository,
            PersistenceTransactionExecutor transactionExecutor,
            ObjectStorageProviderRegistry providerRegistry,
            ObjectStorageProperties objectStorageProperties,
            MediaProperties mediaProperties,
            MagicBytesDetector magicBytesDetector,
            AttachmentTokenSigner attachmentTokenSigner,
            MediaAccessAuthorizer accessAuthorizer,
            MeterRegistry meterRegistry) {
        this(
                mediaRepository,
                transactionExecutor,
                providerRegistry,
                objectStorageProperties,
                mediaProperties,
                magicBytesDetector,
                attachmentTokenSigner,
                accessAuthorizer,
                null,
                meterRegistry);
    }

    public MediaServiceImpl(
            MediaRepository mediaRepository,
            PersistenceTransactionExecutor transactionExecutor,
            ObjectStorageProviderRegistry providerRegistry,
            ObjectStorageProperties objectStorageProperties,
            MediaProperties mediaProperties,
            MagicBytesDetector magicBytesDetector,
            AttachmentTokenSigner attachmentTokenSigner,
            MediaAccessAuthorizer accessAuthorizer,
            MediaTaskWorkerService taskWorkerService,
            MeterRegistry meterRegistry) {
        this.mediaRepository = Objects.requireNonNull(mediaRepository, "mediaRepository");
        this.transactionExecutor = Objects.requireNonNull(transactionExecutor, "transactionExecutor");
        this.providerRegistry = Objects.requireNonNull(providerRegistry, "providerRegistry");
        this.objectStorageProperties = Objects.requireNonNull(objectStorageProperties, "objectStorageProperties");
        this.mediaProperties = Objects.requireNonNull(mediaProperties, "mediaProperties");
        this.magicBytesDetector = Objects.requireNonNull(magicBytesDetector, "magicBytesDetector");
        this.attachmentTokenSigner = attachmentTokenSigner;
        this.accessAuthorizer = Objects.requireNonNull(accessAuthorizer, "accessAuthorizer");
        this.taskWorkerService = taskWorkerService;
        this.meterRegistry = meterRegistry;
        validateConfiguredProfiles(mediaProperties, providerRegistry);
    }

    @Override
    public MediaUploadPlanResult createUpload(MediaCreateUploadCommand command) {
        if (command == null || command.getOwnerId() == null || command.getOwnerId().isBlank() || command.getMediaType() == null) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        long maxBytes = mediaProperties.maxBytesFor(command.getMediaType());
        if (command.getFileSize() <= 0L) {
            CommonLoggers.POSTDEPOT.warn("Rejecting empty media upload: mediaType={}, fileName={}",
                    command.getMediaType(), command.getFileName());
            throw new BusinessException(ErrorCode.MEDIA_UPLOAD_INVALID);
        }
        if (command.getFileSize() > maxBytes) {
            CommonLoggers.POSTDEPOT.warn("Rejecting oversized media upload: mediaType={}, fileName={}, size={}, maxBytes={}",
                    command.getMediaType(), command.getFileName(), command.getFileSize(), maxBytes);
            throw new BusinessException(ErrorCode.MEDIA_FILE_TOO_LARGE);
        }

        String tenantId = normalizeTenant(command.getTenantId());
        String ownerId = command.getOwnerId().trim();
        String storageProfile = resolveStorageProfile(command.getMediaType());
        ObjectStorageProvider provider = providerRegistry.getProvider(storageProfile);
        ObjectStorageCapabilities capabilities = provider.capabilities();

        String bucket = resolveBucket(command.getMediaType(), storageProfile);
        String mediaId = "med_" + UUID.randomUUID().toString().replace("-", "");
        String uploadId = "upl_" + UUID.randomUUID().toString().replace("-", "");
        String objectKeyValue = buildObjectKey(tenantId, command.getMediaType(), mediaId);
        ObjectKey objectKey = new ObjectKey(bucket, objectKeyValue);

        String sanitizedFileName = sanitizeFileName(command.getFileName(), command.getMediaType());
        String declaredMime = normalizeMime(command.getMimeType());
        UploadMode uploadMode = selectUploadMode(command.getFileSize(), capabilities);
        long partSize = uploadMode == UploadMode.MULTIPART
                ? resolvePartSize(command.getFileSize(), capabilities)
                : 0L;
        int totalParts = uploadMode == UploadMode.MULTIPART
                ? (int) ((command.getFileSize() + partSize - 1L) / partSize)
                : 1;

        long nowMs = System.currentTimeMillis();
        Duration urlTtl = Duration.ofSeconds(Math.max(60L, mediaProperties.getUpload().getUploadUrlExpirationSeconds()));
        long sessionExpiresAtMs = nowMs + Math.max(60L, mediaProperties.getUpload().getSessionExpirationSeconds()) * 1000L;

        UploadPlan plan;
        try {
            plan = provider.createUploadPlan(new UploadRequest(
                    objectKey,
                    declaredMime,
                    command.getFileSize(),
                    command.getChecksum(),
                    uploadMode,
                    urlTtl,
                    Map.of("media-id", mediaId, "tenant-id", tenantId)));
        } catch (ObjectStorageException ex) {
            recordUploadMetric(command.getMediaType(), uploadMode, "storage_error");
            throw mapStorageException(ex);
        }

        MediaObject mediaObject = new MediaObject();
        mediaObject.setMediaId(mediaId);
        mediaObject.setTenantId(tenantId);
        mediaObject.setOwnerId(ownerId);
        mediaObject.setMediaType(command.getMediaType());
        mediaObject.setFileName(sanitizedFileName);
        mediaObject.setMimeType(declaredMime);
        mediaObject.setFileSize(command.getFileSize());
        mediaObject.setChecksum(blankToNull(command.getChecksum()));
        mediaObject.setWidth(command.getWidth());
        mediaObject.setHeight(command.getHeight());
        mediaObject.setDurationMs(command.getDurationMs());
        mediaObject.setStorageProfile(storageProfile);
        mediaObject.setBucket(bucket);
        mediaObject.setObjectKey(objectKeyValue);
        mediaObject.setStatus(MediaObjectStatus.UPLOADING);
        mediaObject.setCreatedAt(nowMs);
        mediaObject.setUpdatedAt(nowMs);

        MediaUploadSession session = new MediaUploadSession();
        session.setUploadId(uploadId);
        session.setMediaId(mediaId);
        session.setTenantId(tenantId);
        session.setOwnerId(ownerId);
        session.setProviderUploadId(plan.providerUploadId());
        session.setUploadMode(uploadMode);
        session.setExpectedSize(command.getFileSize());
        session.setExpectedChecksum(blankToNull(command.getChecksum()));
        session.setPartSize(partSize);
        session.setStatus(MediaUploadSessionStatus.OPEN);
        session.setExpiresAt(sessionExpiresAtMs);
        session.setCreatedAt(nowMs);
        session.setUpdatedAt(nowMs);

        transactionExecutor.execute(() -> {
            mediaRepository.saveObject(mediaObject);
            mediaRepository.saveUploadSession(session);
        });

        recordUploadMetric(command.getMediaType(), uploadMode, "created");

        MediaUploadPlanResult result = new MediaUploadPlanResult();
        result.setMediaId(mediaId);
        result.setUploadId(uploadId);
        result.setUploadMode(uploadMode.name());
        result.setUploadUrl(plan.uploadUrl());
        result.setHttpMethod(plan.httpMethod());
        result.setHeaders(new LinkedHashMap<>(plan.headers()));
        result.setPartSize(partSize);
        result.setTotalParts(totalParts);
        result.setExpiresAtMs(plan.expiresAt() == null ? sessionExpiresAtMs : plan.expiresAt().toEpochMilli());
        return result;
    }

    @Override
    public List<MediaUploadPartGrant> createUploadPartGrants(
            String tenantId,
            String requesterUserId,
            String uploadId,
            List<Integer> partNumbers) {
        if (requesterUserId == null || requesterUserId.isBlank()
                || uploadId == null || uploadId.isBlank()
                || partNumbers == null || partNumbers.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        int maxPartsPerCall = Math.max(1, mediaProperties.getUpload().getMaxPartsPerGrantRequest());
        if (partNumbers.size() > maxPartsPerCall) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        String normalizedTenant = normalizeTenant(tenantId);
        MediaUploadSession session = requireOwnedSession(normalizedTenant, requesterUserId.trim(), uploadId.trim());
        if (session.getUploadMode() != UploadMode.MULTIPART) {
            throw new BusinessException(ErrorCode.MEDIA_UPLOAD_INVALID);
        }
        ensureSessionOpenAndNotExpired(session);

        MediaObject mediaObject = mediaRepository.findObjectById(session.getMediaId())
                .orElseThrow(() -> new BusinessException(ErrorCode.MEDIA_NOT_FOUND));
        ObjectStorageProvider provider = providerRegistry.getProvider(mediaObject.getStorageProfile());
        ObjectKey objectKey = new ObjectKey(mediaObject.getBucket(), mediaObject.getObjectKey());
        Duration partTtl = Duration.ofSeconds(Math.max(60L, mediaProperties.getUpload().getUploadUrlExpirationSeconds()));

        List<MediaUploadPartGrant> grants = new ArrayList<>(partNumbers.size());
        for (Integer partNumber : partNumbers) {
            if (partNumber == null || partNumber <= 0) {
                throw new BusinessException(ErrorCode.INVALID_PARAM);
            }
            try {
                UploadPartPlan partPlan = provider.createUploadPartPlan(new UploadPartRequest(
                        objectKey,
                        session.getProviderUploadId(),
                        partNumber,
                        session.getPartSize(),
                        partTtl));
                MediaUploadPartGrant grant = new MediaUploadPartGrant();
                grant.setPartNumber(partPlan.partNumber());
                grant.setUploadUrl(partPlan.uploadUrl());
                grant.setHttpMethod(partPlan.httpMethod());
                grant.setHeaders(new LinkedHashMap<>(partPlan.headers()));
                grant.setExpiresAtMs(partPlan.expiresAt().toEpochMilli());
                grants.add(grant);
            } catch (ObjectStorageException ex) {
                throw mapStorageException(ex);
            }
        }
        return grants;
    }

    @Override
    public MediaCompleteUploadResult completeUpload(
            String tenantId,
            String requesterUserId,
            String uploadId,
            List<MediaCompletedPartInput> parts) {
        if (requesterUserId == null || requesterUserId.isBlank() || uploadId == null || uploadId.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        String normalizedTenant = normalizeTenant(tenantId);
        MediaUploadSession session = requireOwnedSession(normalizedTenant, requesterUserId.trim(), uploadId.trim());
        MediaObject mediaObject = mediaRepository.findObjectById(session.getMediaId())
                .orElseThrow(() -> new BusinessException(ErrorCode.MEDIA_NOT_FOUND));

        // 幂等重放：对象已进入 AVAILABLE 状态时直接返回当前信息与新签发的短期 attachmentToken。
        if (mediaObject.getStatus() == MediaObjectStatus.AVAILABLE
                && session.getStatus() == MediaUploadSessionStatus.COMPLETED) {
            return buildCompleteResult(mediaObject);
        }
        if (mediaObject.getStatus() == MediaObjectStatus.VERIFYING) {
            throw new BusinessException(ErrorCode.MESSAGE_IN_PROGRESS);
        }
        ensureSessionOpenAndNotExpired(session);
        if (mediaObject.getStatus() == MediaObjectStatus.FAILED
                || mediaObject.getStatus() == MediaObjectStatus.EXPIRED
                || mediaObject.getStatus() == MediaObjectStatus.DELETED) {
            throw new BusinessException(ErrorCode.MEDIA_UNAVAILABLE);
        }

        long verifyingAt = System.currentTimeMillis();
        mediaObject.setStatus(MediaObjectStatus.VERIFYING);
        mediaObject.setUpdatedAt(verifyingAt);
        mediaRepository.updateObject(mediaObject);

        ObjectStorageProvider provider = providerRegistry.getProvider(mediaObject.getStorageProfile());
        ObjectKey objectKey = new ObjectKey(mediaObject.getBucket(), mediaObject.getObjectKey());

        try {
            if (session.getUploadMode() == UploadMode.MULTIPART) {
                if (parts == null || parts.isEmpty()) {
                    throw new BusinessException(ErrorCode.MEDIA_UPLOAD_INVALID);
                }
                List<CompletedPart> completedParts = parts.stream()
                        .map(part -> new CompletedPart(part.getPartNumber(), part.getEtag()))
                        .toList();
                provider.completeMultipartUpload(new CompleteUploadRequest(
                        objectKey, session.getProviderUploadId(), completedParts));
            }

            StorageObjectMetadata physicalMeta = provider.headObject(objectKey);
            long maxAllowed = mediaProperties.maxBytesFor(mediaObject.getMediaType());
            if (physicalMeta.contentLength() <= 0L) {
                markVerificationFailed(mediaObject, session);
                recordUploadMetric(mediaObject.getMediaType(), session.getUploadMode(), "size_rejected");
                throw new BusinessException(ErrorCode.MEDIA_UPLOAD_INVALID);
            }
            if (physicalMeta.contentLength() > maxAllowed) {
                markVerificationFailed(mediaObject, session);
                recordUploadMetric(mediaObject.getMediaType(), session.getUploadMode(), "size_rejected");
                throw new BusinessException(ErrorCode.MEDIA_FILE_TOO_LARGE);
            }

            byte[] headerBytes = provider.readRange(objectKey, 0L, MagicBytesDetector.PROBE_LENGTH_BYTES);
            Optional<String> verifiedMime = magicBytesDetector.validateAndResolveMime(
                    mediaObject.getMediaType(), mediaObject.getMimeType(), headerBytes);
            if (verifiedMime.isEmpty()) {
                markVerificationFailed(mediaObject, session);
                recordUploadMetric(mediaObject.getMediaType(), session.getUploadMode(), "mime_rejected");
                throw new BusinessException(ErrorCode.MEDIA_UPLOAD_INVALID);
            }

            long completedAt = System.currentTimeMillis();
            mediaObject.setFileSize(physicalMeta.contentLength());
            mediaObject.setMimeType(verifiedMime.get());
            if (physicalMeta.checksum() != null && !physicalMeta.checksum().isBlank()) {
                mediaObject.setChecksum(physicalMeta.checksum());
            }
            mediaObject.setStatus(MediaObjectStatus.AVAILABLE);
            mediaObject.setUpdatedAt(completedAt);

            session.setStatus(MediaUploadSessionStatus.COMPLETED);
            session.setUpdatedAt(completedAt);

            transactionExecutor.execute(() -> {
                mediaRepository.updateObject(mediaObject);
                mediaRepository.updateUploadSession(session);
            });

            if (taskWorkerService != null) {
                taskWorkerService.enqueueThumbnailTaskIfEligible(mediaObject);
            }

            recordUploadMetric(mediaObject.getMediaType(), session.getUploadMode(), "completed");
            return buildCompleteResult(mediaObject);
        } catch (BusinessException ex) {
            throw ex;
        } catch (ObjectStorageException ex) {
            markVerificationFailed(mediaObject, session);
            recordUploadMetric(mediaObject.getMediaType(), session.getUploadMode(), "storage_error");
            throw mapStorageException(ex);
        }
    }

    @Override
    public void abortUpload(String tenantId, String requesterUserId, String uploadId) {
        if (requesterUserId == null || requesterUserId.isBlank() || uploadId == null || uploadId.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        String normalizedTenant = normalizeTenant(tenantId);
        MediaUploadSession session = requireOwnedSession(normalizedTenant, requesterUserId.trim(), uploadId.trim());
        if (session.getStatus() == MediaUploadSessionStatus.ABORTED
                || session.getStatus() == MediaUploadSessionStatus.EXPIRED) {
            return;
        }
        if (session.getStatus() == MediaUploadSessionStatus.COMPLETED) {
            throw new BusinessException(ErrorCode.MEDIA_UNAVAILABLE);
        }
        MediaObject mediaObject = mediaRepository.findObjectById(session.getMediaId())
                .orElseThrow(() -> new BusinessException(ErrorCode.MEDIA_NOT_FOUND));

        if (session.getUploadMode() == UploadMode.MULTIPART && session.getProviderUploadId() != null) {
            ObjectStorageProvider provider = providerRegistry.getProvider(mediaObject.getStorageProfile());
            provider.abortMultipartUpload(new AbortUploadRequest(
                    new ObjectKey(mediaObject.getBucket(), mediaObject.getObjectKey()),
                    session.getProviderUploadId()));
        }
        long nowMs = System.currentTimeMillis();
        session.setStatus(MediaUploadSessionStatus.ABORTED);
        session.setUpdatedAt(nowMs);
        mediaObject.setStatus(MediaObjectStatus.FAILED);
        mediaObject.setUpdatedAt(nowMs);
        transactionExecutor.execute(() -> {
            mediaRepository.updateUploadSession(session);
            mediaRepository.updateObject(mediaObject);
        });
    }

    @Override
    public MediaObjectInfo getMediaObject(String tenantId, String requesterUserId, String mediaId) {
        if (requesterUserId == null || requesterUserId.isBlank() || mediaId == null || mediaId.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        String normalizedTenant = normalizeTenant(tenantId);
        MediaObject mediaObject = mediaRepository.findObjectById(mediaId.trim())
                .orElseThrow(() -> new BusinessException(ErrorCode.MEDIA_NOT_FOUND));
        if (!normalizedTenant.equals(normalizeTenant(mediaObject.getTenantId()))) {
            throw new BusinessException(ErrorCode.MEDIA_ACCESS_DENIED);
        }
        Map<String, Boolean> decisions = accessAuthorizer.authorizeBatch(
                normalizedTenant, requesterUserId.trim(), List.of(mediaObject));
        if (!Boolean.TRUE.equals(decisions.get(mediaObject.getMediaId()))) {
            throw new BusinessException(ErrorCode.MEDIA_ACCESS_DENIED);
        }
        MediaObjectInfo info = toInfo(mediaObject);
        info.setVariants(loadVisibleVariants(mediaObject.getMediaId()));
        return info;
    }

    @Override
    public MediaDownloadGrantResult createDownloadGrant(String tenantId, String requesterUserId, String mediaId) {
        return createDownloadGrant(tenantId, requesterUserId, mediaId, MediaVariantType.ORIGINAL);
    }

    @Override
    public MediaDownloadGrantResult createDownloadGrant(
            String tenantId,
            String requesterUserId,
            String mediaId,
            MediaVariantType variantType) {
        if (mediaId == null || mediaId.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        List<MediaDownloadGrantResult> batch = createDownloadGrants(
                tenantId, requesterUserId, List.of(mediaId.trim()), variantType);
        MediaDownloadGrantResult single = batch.get(0);
        if (!single.isAllowed()) {
            ErrorCode code = single.getErrorCode() == null
                    ? ErrorCode.MEDIA_ACCESS_DENIED
                    : ErrorCode.fromCode(single.getErrorCode());
            throw new BusinessException(code);
        }
        return single;
    }

    @Override
    public List<MediaDownloadGrantResult> createDownloadGrants(
            String tenantId,
            String requesterUserId,
            List<String> mediaIds) {
        return createDownloadGrants(tenantId, requesterUserId, mediaIds, MediaVariantType.ORIGINAL);
    }

    @Override
    public List<MediaDownloadGrantResult> createDownloadGrants(
            String tenantId,
            String requesterUserId,
            List<String> mediaIds,
            MediaVariantType variantType) {
        if (requesterUserId == null || requesterUserId.isBlank() || mediaIds == null || mediaIds.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        int maxBatch = Math.max(1, mediaProperties.getDownload().getMaxBatchSize());
        if (mediaIds.size() > maxBatch) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }

        MediaVariantType requestedVariant = variantType == null ? MediaVariantType.ORIGINAL : variantType;
        String normalizedTenant = normalizeTenant(tenantId);
        String normalizedUser = requesterUserId.trim();
        List<String> requestedIds = mediaIds.stream()
                .map(id -> id == null ? "" : id.trim())
                .toList();

        List<MediaObject> foundObjects = mediaRepository.findObjectsByIds(requestedIds);
        Map<String, MediaObject> byId = new LinkedHashMap<>();
        List<MediaObject> authCandidates = new ArrayList<>();
        for (MediaObject obj : foundObjects) {
            byId.put(obj.getMediaId(), obj);
            if (obj.getStatus() == MediaObjectStatus.AVAILABLE
                    && normalizedTenant.equals(normalizeTenant(obj.getTenantId()))) {
                authCandidates.add(obj);
            }
        }

        Map<String, Boolean> authDecisions = authCandidates.isEmpty()
                ? Map.of()
                : accessAuthorizer.authorizeBatch(normalizedTenant, normalizedUser, authCandidates);

        Map<String, MediaVariant> availableVariants = Map.of();
        if (requestedVariant != MediaVariantType.ORIGINAL && !authCandidates.isEmpty()) {
            List<String> allowedIds = authCandidates.stream()
                    .map(MediaObject::getMediaId)
                    .filter(id -> Boolean.TRUE.equals(authDecisions.get(id)))
                    .toList();
            if (!allowedIds.isEmpty()) {
                Map<String, MediaVariant> variantByMediaId = new LinkedHashMap<>();
                for (MediaVariant variant : mediaRepository.findVariantsByMediaIds(allowedIds)) {
                    if (variant.getVariantType() == requestedVariant
                            && variant.getStatus() == MediaVariantStatus.AVAILABLE) {
                        variantByMediaId.put(variant.getMediaId(), variant);
                    }
                }
                availableVariants = variantByMediaId;
            }
        }

        Duration downloadTtl = Duration.ofSeconds(Math.max(60L, mediaProperties.getDownload().getUrlExpirationSeconds()));
        List<MediaDownloadGrantResult> results = new ArrayList<>(requestedIds.size());
        for (String mediaId : requestedIds) {
            MediaObject obj = byId.get(mediaId);
            if (obj == null) {
                recordDownloadMetric("not_found");
                results.add(deniedGrant(mediaId, ErrorCode.MEDIA_NOT_FOUND, ErrorCode.MEDIA_NOT_FOUND.getDesc()));
                continue;
            }
            if (!normalizedTenant.equals(normalizeTenant(obj.getTenantId()))) {
                recordDownloadMetric("denied");
                results.add(deniedGrant(mediaId, ErrorCode.MEDIA_ACCESS_DENIED, ErrorCode.MEDIA_ACCESS_DENIED.getDesc()));
                continue;
            }
            if (obj.getStatus() != MediaObjectStatus.AVAILABLE) {
                recordDownloadMetric("unavailable");
                results.add(deniedGrant(mediaId, ErrorCode.MEDIA_UNAVAILABLE, "Media status is " + obj.getStatus()));
                continue;
            }
            if (!Boolean.TRUE.equals(authDecisions.get(mediaId))) {
                recordDownloadMetric("denied");
                results.add(deniedGrant(mediaId, ErrorCode.MEDIA_ACCESS_DENIED, ErrorCode.MEDIA_ACCESS_DENIED.getDesc()));
                continue;
            }
            try {
                MediaVariant chosenVariant = availableVariants.get(mediaId);
                MediaDownloadGrantResult item = buildDownloadGrantResult(obj, chosenVariant, downloadTtl);
                results.add(item);
                recordDownloadMetric("allowed");
            } catch (ObjectStorageException ex) {
                recordDownloadMetric("storage_error");
                results.add(deniedGrant(mediaId, ErrorCode.MEDIA_STORAGE_ERROR, ex.getMessage()));
            }
        }
        return results;
    }

    @Override
    public void deleteMedia(String tenantId, String requesterUserId, String mediaId) {
        if (requesterUserId == null || requesterUserId.isBlank() || mediaId == null || mediaId.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        String normalizedTenant = normalizeTenant(tenantId);
        MediaObject mediaObject = mediaRepository.findObjectById(mediaId.trim())
                .orElseThrow(() -> new BusinessException(ErrorCode.MEDIA_NOT_FOUND));
        if (!normalizedTenant.equals(normalizeTenant(mediaObject.getTenantId()))
                || !requesterUserId.trim().equals(mediaObject.getOwnerId())) {
            throw new BusinessException(ErrorCode.MEDIA_ACCESS_DENIED);
        }
        if (mediaObject.getStatus() == MediaObjectStatus.DELETED) {
            return;
        }
        long nowMs = System.currentTimeMillis();
        mediaObject.setStatus(MediaObjectStatus.DELETING);
        mediaObject.setUpdatedAt(nowMs);
        mediaRepository.updateObject(mediaObject);

        try {
            deleteAssociatedVariants(mediaObject.getMediaId(), nowMs);
            ObjectStorageProvider provider = providerRegistry.getProvider(mediaObject.getStorageProfile());
            provider.deleteObject(new ObjectKey(mediaObject.getBucket(), mediaObject.getObjectKey()));
            mediaObject.setStatus(MediaObjectStatus.DELETED);
            mediaObject.setUpdatedAt(System.currentTimeMillis());
            mediaRepository.updateObject(mediaObject);
        } catch (ObjectStorageException ex) {
            mediaObject.setStatus(MediaObjectStatus.FAILED);
            mediaObject.setUpdatedAt(System.currentTimeMillis());
            mediaRepository.updateObject(mediaObject);
            throw mapStorageException(ex);
        }
    }

    private MediaUploadSession requireOwnedSession(String tenantId, String requesterUserId, String uploadId) {
        MediaUploadSession session = mediaRepository.findUploadSessionById(uploadId)
                .orElseThrow(() -> new BusinessException(ErrorCode.MEDIA_UPLOAD_SESSION_NOT_FOUND));
        if (!tenantId.equals(normalizeTenant(session.getTenantId()))
                || !requesterUserId.equals(session.getOwnerId())) {
            throw new BusinessException(ErrorCode.MEDIA_ACCESS_DENIED);
        }
        return session;
    }

    private void ensureSessionOpenAndNotExpired(MediaUploadSession session) {
        if (session.getStatus() != MediaUploadSessionStatus.OPEN) {
            throw new BusinessException(ErrorCode.MEDIA_UPLOAD_SESSION_NOT_FOUND);
        }
        if (System.currentTimeMillis() > session.getExpiresAt()) {
            session.setStatus(MediaUploadSessionStatus.EXPIRED);
            session.setUpdatedAt(System.currentTimeMillis());
            mediaRepository.updateUploadSession(session);
            throw new BusinessException(ErrorCode.MEDIA_UPLOAD_SESSION_NOT_FOUND);
        }
    }

    private void markVerificationFailed(MediaObject mediaObject, MediaUploadSession session) {
        long nowMs = System.currentTimeMillis();
        mediaObject.setStatus(MediaObjectStatus.FAILED);
        mediaObject.setUpdatedAt(nowMs);
        session.setStatus(MediaUploadSessionStatus.ABORTED);
        session.setUpdatedAt(nowMs);
        try {
            transactionExecutor.execute(() -> {
                mediaRepository.updateObject(mediaObject);
                mediaRepository.updateUploadSession(session);
            });
        } catch (RuntimeException ex) {
            CommonLoggers.POSTDEPOT.warn("Failed to mark media verification failure: mediaId={}", mediaObject.getMediaId(), ex);
        }
    }

    private MediaCompleteUploadResult buildCompleteResult(MediaObject mediaObject) {
        MediaCompleteUploadResult result = new MediaCompleteUploadResult();
        result.setMedia(toInfo(mediaObject));
        if (mediaObject.getMediaType().isChatAttachment()
                && attachmentTokenSigner != null
                && attachmentTokenSigner.isConfigured()) {
            String token = attachmentTokenSigner.issue(
                    mediaObject.getMediaId(),
                    mediaObject.getOwnerId(),
                    mediaObject.getTenantId(),
                    mediaObject.getMediaType().toContentType());
            long expiresAtMs = attachmentTokenSigner.parseAndVerify(token).expiresAtMs();
            result.setAttachmentToken(token);
            result.setAttachmentTokenExpiresAtMs(expiresAtMs);
        }
        return result;
    }

    private UploadMode selectUploadMode(long fileSize, ObjectStorageCapabilities capabilities) {
        if (capabilities.multipartUpload() && fileSize >= mediaProperties.getUpload().getMultipartThresholdBytes()) {
            return UploadMode.MULTIPART;
        }
        return UploadMode.PUT;
    }

    private long resolvePartSize(long fileSize, ObjectStorageCapabilities capabilities) {
        long configured = Math.max(capabilities.minPartSizeBytes(), mediaProperties.getUpload().getPartSizeBytes());
        int maxParts = Math.max(1, capabilities.maxPartCount());
        long minRequired = (fileSize + maxParts - 1L) / maxParts;
        return Math.max(configured, minRequired);
    }

    private MediaDownloadGrantResult buildDownloadGrantResult(
            MediaObject obj,
            MediaVariant variant,
            Duration downloadTtl) {
        String storageProfile = variant != null ? variant.getStorageProfile() : obj.getStorageProfile();
        String bucket = variant != null ? variant.getBucket() : obj.getBucket();
        String objectKeyValue = variant != null ? variant.getObjectKey() : obj.getObjectKey();
        String mimeType = variant != null ? variant.getMimeType() : obj.getMimeType();

        String avatarPublicBaseUrl = blankToNull(mediaProperties.getStorage().getAvatarPublicBaseUrl());
        if (obj.getMediaType() == MediaType.AVATAR && avatarPublicBaseUrl != null) {
            String normalizedBase = avatarPublicBaseUrl.endsWith("/")
                    ? avatarPublicBaseUrl.substring(0, avatarPublicBaseUrl.length() - 1)
                    : avatarPublicBaseUrl;
            long publicTtlSeconds = Math.max(60L, mediaProperties.getStorage().getAvatarPublicUrlTtlSeconds());
            MediaDownloadGrantResult item = new MediaDownloadGrantResult();
            item.setMediaId(obj.getMediaId());
            item.setAllowed(true);
            item.setDownloadUrl(normalizedBase + "/" + objectKeyValue);
            item.setHeaders(new LinkedHashMap<>());
            item.setExpiresAtMs(System.currentTimeMillis() + publicTtlSeconds * 1000L);
            return item;
        }
        ObjectStorageProvider provider = providerRegistry.getProvider(storageProfile);
        String disposition = variant != null ? "inline" : buildContentDisposition(obj);
        DownloadGrant grant = provider.createDownloadGrant(new DownloadRequest(
                new ObjectKey(bucket, objectKeyValue),
                downloadTtl,
                mimeType,
                disposition));
        MediaDownloadGrantResult item = new MediaDownloadGrantResult();
        item.setMediaId(obj.getMediaId());
        item.setAllowed(true);
        item.setDownloadUrl(grant.downloadUrl());
        item.setHeaders(new LinkedHashMap<>(grant.headers()));
        item.setExpiresAtMs(grant.expiresAt().toEpochMilli());
        return item;
    }

    private List<MediaVariantInfo> loadVisibleVariants(String mediaId) {
        List<MediaVariant> variants = mediaRepository.findVariantsByMediaIds(List.of(mediaId));
        if (variants == null || variants.isEmpty()) {
            return List.of();
        }
        List<MediaVariantInfo> infos = new ArrayList<>(variants.size());
        for (MediaVariant variant : variants) {
            if (variant.getStatus() == MediaVariantStatus.DELETED) {
                continue;
            }
            MediaVariantInfo info = new MediaVariantInfo();
            info.setVariantId(variant.getVariantId());
            info.setVariantType(variant.getVariantType());
            info.setMimeType(variant.getMimeType());
            info.setFileSize(variant.getFileSize());
            info.setWidth(variant.getWidth());
            info.setHeight(variant.getHeight());
            info.setStatus(variant.getStatus());
            infos.add(info);
        }
        return infos;
    }

    private void deleteAssociatedVariants(String mediaId, long nowMs) {
        List<MediaVariant> variants = mediaRepository.findVariantsByMediaIds(List.of(mediaId));
        for (MediaVariant variant : variants) {
            if (variant.getStatus() == MediaVariantStatus.DELETED) {
                continue;
            }
            ObjectStorageProvider variantProvider = providerRegistry.getProvider(variant.getStorageProfile());
            variantProvider.deleteObject(new ObjectKey(variant.getBucket(), variant.getObjectKey()));
            variant.setStatus(MediaVariantStatus.DELETED);
            variant.setUpdatedAt(nowMs);
            mediaRepository.updateVariant(variant);
        }
    }

    private static void validateConfiguredProfiles(
            MediaProperties mediaProperties,
            ObjectStorageProviderRegistry providerRegistry) {
        for (Map.Entry<MediaType, String> entry : mediaProperties.getStorage().getProfileByType().entrySet()) {
            String profile = blankToNull(entry.getValue());
            if (profile != null && !providerRegistry.hasProfile(profile)) {
                throw new IllegalStateException(
                        "Configured storage profile '" + profile + "' for mediaType " + entry.getKey()
                                + " is not registered; available=" + providerRegistry.profileNames());
            }
        }
    }

    private String resolveStorageProfile(MediaType mediaType) {
        String configured = blankToNull(mediaProperties.getStorage().getProfileByType().get(mediaType));
        return configured != null ? configured : providerRegistry.getDefaultProfile();
    }

    private String resolveBucket(MediaType mediaType, String storageProfile) {
        String explicitBucket = blankToNull(mediaProperties.getStorage().getBucketByType().get(mediaType));
        if (explicitBucket != null) {
            return explicitBucket;
        }
        String dedicatedProfile = blankToNull(mediaProperties.getStorage().getProfileByType().get(mediaType));
        if (dedicatedProfile != null) {
            ObjectStorageProviderProperties dedicatedCfg = objectStorageProperties.getProviders().get(dedicatedProfile);
            if (dedicatedCfg != null && blankToNull(dedicatedCfg.getBucket()) != null) {
                return dedicatedCfg.getBucket().trim();
            }
        }
        if (mediaType == MediaType.AVATAR) {
            String avatarBucket = blankToNull(mediaProperties.getStorage().getAvatarBucket());
            if (avatarBucket != null) {
                return avatarBucket;
            }
        }
        ObjectStorageProviderProperties cfg = objectStorageProperties.getProviders().get(storageProfile);
        if (cfg != null && blankToNull(cfg.getBucket()) != null) {
            return cfg.getBucket().trim();
        }
        return DEFAULT_BUCKET_FALLBACK;
    }

    private static String buildObjectKey(String tenantId, MediaType mediaType, String mediaId) {
        ZonedDateTime utc = Instant.now().atZone(ZoneOffset.UTC);
        return String.format("%s/%s/%04d/%02d/%s",
                tenantId,
                mediaType.name().toLowerCase(Locale.ROOT),
                utc.getYear(),
                utc.getMonthValue(),
                mediaId);
    }

    private static String sanitizeFileName(String rawName, MediaType mediaType) {
        if (rawName == null || rawName.isBlank()) {
            return mediaType.name().toLowerCase(Locale.ROOT);
        }
        String cleaned = rawName.replace('\\', '/');
        int lastSlash = cleaned.lastIndexOf('/');
        if (lastSlash >= 0) {
            cleaned = cleaned.substring(lastSlash + 1);
        }
        cleaned = cleaned.replaceAll("[\\r\\n\\t\\p{Cntrl}\"]", "").trim();
        if (cleaned.isEmpty()) {
            return mediaType.name().toLowerCase(Locale.ROOT);
        }
        return cleaned.length() > 255 ? cleaned.substring(0, 255) : cleaned;
    }

    private static String normalizeMime(String mimeType) {
        if (mimeType == null || mimeType.isBlank()) {
            return "application/octet-stream";
        }
        return mimeType.trim().toLowerCase(Locale.ROOT);
    }

    private static String normalizeTenant(String tenantId) {
        return (tenantId == null || tenantId.isBlank()) ? DEFAULT_TENANT_ID : tenantId.trim();
    }

    private static String blankToNull(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    private static String buildContentDisposition(MediaObject obj) {
        if (obj.getMediaType() == MediaType.IMAGE
                || obj.getMediaType() == MediaType.AVATAR
                || obj.getMediaType() == MediaType.VOICE) {
            return "inline";
        }
        String fileName = sanitizeFileName(obj.getFileName(), obj.getMediaType());
        String encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20");
        return "attachment; filename*=UTF-8''" + encoded;
    }

    private static MediaDownloadGrantResult deniedGrant(String mediaId, ErrorCode code, String message) {
        MediaDownloadGrantResult item = new MediaDownloadGrantResult();
        item.setMediaId(mediaId);
        item.setAllowed(false);
        item.setErrorCode(code.getCode());
        item.setErrorMessage(message);
        return item;
    }

    private static MediaObjectInfo toInfo(MediaObject obj) {
        MediaObjectInfo info = new MediaObjectInfo();
        info.setMediaId(obj.getMediaId());
        info.setOwnerId(obj.getOwnerId());
        info.setMediaType(obj.getMediaType());
        info.setFileName(obj.getFileName());
        info.setMimeType(obj.getMimeType());
        info.setFileSize(obj.getFileSize());
        info.setChecksum(obj.getChecksum());
        info.setWidth(obj.getWidth());
        info.setHeight(obj.getHeight());
        info.setDurationMs(obj.getDurationMs());
        info.setStatus(obj.getStatus());
        info.setCreatedAt(obj.getCreatedAt());
        info.setUpdatedAt(obj.getUpdatedAt());
        return info;
    }

    private static BusinessException mapStorageException(ObjectStorageException ex) {
        if (ex.getErrorCode() == ObjectStorageErrorCode.OBJECT_NOT_FOUND) {
            return new BusinessException(ErrorCode.MEDIA_NOT_FOUND);
        }
        if (ex.getErrorCode() == ObjectStorageErrorCode.UPLOAD_SESSION_NOT_FOUND) {
            return new BusinessException(ErrorCode.MEDIA_UPLOAD_SESSION_NOT_FOUND);
        }
        if (ex.getErrorCode() == ObjectStorageErrorCode.PART_INVALID
                || ex.getErrorCode() == ObjectStorageErrorCode.CHECKSUM_MISMATCH
                || ex.getErrorCode() == ObjectStorageErrorCode.INVALID_ARGUMENT) {
            return new BusinessException(ErrorCode.MEDIA_UPLOAD_INVALID);
        }
        return new BusinessException(ErrorCode.MEDIA_STORAGE_ERROR);
    }

    private void recordUploadMetric(MediaType mediaType, UploadMode mode, String result) {
        if (meterRegistry == null) {
            return;
        }
        meterRegistry.counter("cheeseim_media_upload_total",
                "media_type", mediaType.name().toLowerCase(Locale.ROOT),
                "mode", mode.name().toLowerCase(Locale.ROOT),
                "result", result).increment();
    }

    private void recordDownloadMetric(String result) {
        if (meterRegistry == null) {
            return;
        }
        meterRegistry.counter("cheeseim_media_download_grant_total", "result", result).increment();
    }
}
