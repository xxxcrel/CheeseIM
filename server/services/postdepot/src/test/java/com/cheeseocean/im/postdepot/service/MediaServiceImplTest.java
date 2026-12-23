package com.cheeseocean.im.postdepot.service;

import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.media.MediaCompleteUploadResult;
import com.cheeseocean.im.common.api.media.MediaCompletedPartInput;
import com.cheeseocean.im.common.api.media.MediaCreateUploadCommand;
import com.cheeseocean.im.common.api.media.MediaDownloadGrantResult;
import com.cheeseocean.im.common.api.media.MediaObjectStatus;
import com.cheeseocean.im.common.api.media.MediaType;
import com.cheeseocean.im.common.api.media.MediaUploadPartGrant;
import com.cheeseocean.im.common.api.media.MediaUploadPlanResult;
import com.cheeseocean.im.common.api.media.MediaUploadSessionStatus;
import com.cheeseocean.im.common.core.business.model.MediaObject;
import com.cheeseocean.im.common.core.business.model.MediaUploadSession;
import com.cheeseocean.im.common.core.business.transaction.PersistenceTransactionExecutor;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageErrorCode;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageException;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProperties;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProvider;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProviderProperties;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProviderRegistry;
import com.cheeseocean.im.common.core.objectstorage.token.AttachmentTokenClaims;
import com.cheeseocean.im.common.core.objectstorage.token.AttachmentTokenProperties;
import com.cheeseocean.im.common.core.objectstorage.token.AttachmentTokenSigner;
import com.cheeseocean.im.postdepot.config.MediaProperties;
import com.cheeseocean.im.objectstorage.local.LocalObjectStorageProvider;
import com.cheeseocean.im.objectstorage.local.LocalObjectStorageProviderFactory;
import com.cheeseocean.im.storage.jdbc.business.JdbcMediaRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MediaServiceImplTest {

    private static final String TOKEN_SECRET = "cheeseim-phase3-media-attachment-token-secret-32b";
    private static final String LOCAL_TRANSFER_SECRET = "cheeseim-phase3-local-transfer-secret-32bytes-ok";

    @TempDir
    Path tempDir;

    private Connection connection;
    private JdbcMediaRepository mediaRepository;
    private LocalObjectStorageProvider localProvider;
    private AttachmentTokenSigner tokenSigner;
    private MediaServiceImpl mediaService;
    private MediaOrphanCleanupService cleanupService;
    private MediaProperties mediaProperties;

    @BeforeEach
    void setUp() throws Exception {
        String dbName = "media_" + UUID.randomUUID().toString().replace("-", "");
        this.connection = DriverManager.getConnection("jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE", "sa", "");
        try (Statement st = connection.createStatement()) {
            st.execute("""
                    CREATE TABLE im_media_object (
                        media_id        VARCHAR(128) NOT NULL PRIMARY KEY,
                        tenant_id       VARCHAR(64)  NOT NULL DEFAULT 'default',
                        owner_id        VARCHAR(128) NOT NULL,
                        media_type      VARCHAR(32)  NOT NULL,
                        file_name       VARCHAR(512),
                        mime_type       VARCHAR(128) NOT NULL,
                        file_size       BIGINT       NOT NULL DEFAULT 0,
                        checksum        VARCHAR(128),
                        width           INTEGER,
                        height          INTEGER,
                        duration_ms     INTEGER,
                        storage_profile VARCHAR(64)  NOT NULL,
                        bucket          VARCHAR(128) NOT NULL,
                        object_key      VARCHAR(512) NOT NULL,
                        status          VARCHAR(32)  NOT NULL,
                        created_at      BIGINT       NOT NULL DEFAULT 0,
                        updated_at      BIGINT       NOT NULL DEFAULT 0
                    )
                    """);
            st.execute("""
                    CREATE TABLE im_media_upload_session (
                        upload_id          VARCHAR(128) NOT NULL PRIMARY KEY,
                        media_id           VARCHAR(128) NOT NULL UNIQUE,
                        tenant_id          VARCHAR(64)  NOT NULL DEFAULT 'default',
                        owner_id           VARCHAR(128) NOT NULL,
                        provider_upload_id VARCHAR(256),
                        upload_mode        VARCHAR(32)  NOT NULL,
                        expected_size      BIGINT       NOT NULL DEFAULT 0,
                        expected_checksum  VARCHAR(128),
                        part_size          BIGINT       NOT NULL DEFAULT 0,
                        status             VARCHAR(32)  NOT NULL,
                        expires_at         BIGINT       NOT NULL DEFAULT 0,
                        created_at         BIGINT       NOT NULL DEFAULT 0,
                        updated_at         BIGINT       NOT NULL DEFAULT 0
                    )
                    """);
            st.execute("""
                    CREATE TABLE im_media_variant (
                        variant_id      VARCHAR(128) NOT NULL PRIMARY KEY,
                        media_id        VARCHAR(128) NOT NULL,
                        tenant_id       VARCHAR(64)  NOT NULL DEFAULT 'default',
                        variant_type    VARCHAR(32)  NOT NULL,
                        storage_profile VARCHAR(64)  NOT NULL,
                        bucket          VARCHAR(128) NOT NULL,
                        object_key      VARCHAR(512) NOT NULL,
                        mime_type       VARCHAR(128) NOT NULL,
                        file_size       BIGINT       NOT NULL DEFAULT 0,
                        width           INTEGER,
                        height          INTEGER,
                        status          VARCHAR(32)  NOT NULL,
                        created_at      BIGINT       NOT NULL DEFAULT 0,
                        updated_at      BIGINT       NOT NULL DEFAULT 0,
                        CONSTRAINT uq_im_media_variant_media_type UNIQUE (media_id, variant_type)
                    )
                    """);
            st.execute("""
                    CREATE TABLE im_media_task (
                        task_id          VARCHAR(128) NOT NULL PRIMARY KEY,
                        media_id         VARCHAR(128) NOT NULL,
                        tenant_id        VARCHAR(64)  NOT NULL DEFAULT 'default',
                        task_type        VARCHAR(64)  NOT NULL,
                        status           VARCHAR(32)  NOT NULL,
                        retry_count      INTEGER      NOT NULL DEFAULT 0,
                        max_retries      INTEGER      NOT NULL DEFAULT 5,
                        next_retry_at    BIGINT       NOT NULL DEFAULT 0,
                        lease_owner      VARCHAR(128),
                        lease_expires_at BIGINT       NOT NULL DEFAULT 0,
                        last_error       VARCHAR(1024),
                        created_at       BIGINT       NOT NULL DEFAULT 0,
                        updated_at       BIGINT       NOT NULL DEFAULT 0,
                        CONSTRAINT uq_im_media_task_media_type UNIQUE (media_id, task_type)
                    )
                    """);
        }
        DSLContext dsl = DSL.using(connection, SQLDialect.H2);
        this.mediaRepository = new JdbcMediaRepository(dsl);

        ObjectStorageProperties osProps = new ObjectStorageProperties();
        osProps.setDefaultProfile("primary");
        ObjectStorageProviderProperties localCfg = new ObjectStorageProviderProperties();
        localCfg.setProvider("local");
        localCfg.setBucket("cheeseim-media");
        localCfg.setRootPath(tempDir.toString());
        localCfg.setTransferTokenSecret(LOCAL_TRANSFER_SECRET);
        osProps.setProviders(Map.of("primary", localCfg));

        ObjectStorageProviderRegistry registry = ObjectStorageProviderRegistry.fromProperties(
                osProps, List.of(new LocalObjectStorageProviderFactory(new ObjectMapper())));
        this.localProvider = (LocalObjectStorageProvider) registry.getDefaultProvider();

        AttachmentTokenProperties tokenProps = new AttachmentTokenProperties();
        tokenProps.setSecret(TOKEN_SECRET);
        this.tokenSigner = new AttachmentTokenSigner(tokenProps);

        this.mediaProperties = new MediaProperties();
        this.mediaProperties.getUpload().setMultipartThresholdBytes(16L);
        this.mediaProperties.getUpload().setPartSizeBytes(8L);

        PersistenceTransactionExecutor directTx = Runnable::run;

        MediaAccessAuthorizer authorizer = (tenantId, requesterUserId, objs) -> {
            Map<String, Boolean> map = new LinkedHashMap<>();
            for (MediaObject obj : objs) {
                map.put(obj.getMediaId(), obj.getMediaType() == MediaType.AVATAR || requesterUserId.equals(obj.getOwnerId()));
            }
            return map;
        };

        this.mediaService = new MediaServiceImpl(
                mediaRepository,
                directTx,
                registry,
                osProps,
                mediaProperties,
                new MagicBytesDetector(),
                tokenSigner,
                authorizer,
                null,
                new SimpleMeterRegistry());
        this.cleanupService = new MediaOrphanCleanupService(mediaRepository, registry, mediaProperties);
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void springResolvesWorkerAndMetricsIndependently(boolean withWorker, boolean withMetrics) {
        try (var context = new AnnotationConfigApplicationContext()) {
            var beans = context.getBeanFactory();
            beans.registerSingleton("mediaRepository", mediaRepository);
            beans.registerSingleton("transactions", (PersistenceTransactionExecutor) Runnable::run);
            beans.registerSingleton("providers", mock(ObjectStorageProviderRegistry.class));
            beans.registerSingleton("objectStorage", new ObjectStorageProperties());
            beans.registerSingleton("mediaProperties", new MediaProperties());
            beans.registerSingleton("detector", new MagicBytesDetector());
            beans.registerSingleton("signer", tokenSigner);
            beans.registerSingleton("authorizer", mock(MediaAccessAuthorizer.class));
            MediaTaskWorkerService worker = withWorker ? mock(MediaTaskWorkerService.class) : null;
            SimpleMeterRegistry meters = withMetrics ? new SimpleMeterRegistry() : null;
            if (withWorker) beans.registerSingleton("worker", worker);
            if (withMetrics) beans.registerSingleton("metrics", meters);
            context.refresh();

            MediaServiceImpl service = beans.createBean(MediaServiceImpl.class);
            assertThat(service).extracting("taskWorkerService", "meterRegistry").containsExactly(worker, meters);
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        if (connection != null) {
            connection.close();
        }
    }

    @Test
    void shouldCompleteSinglePutImageUploadIdempotentlyAndAuthorizeDownload() {
        byte[] pngPayload = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4};

        MediaCreateUploadCommand cmd = new MediaCreateUploadCommand();
        cmd.setOwnerId("alice");
        cmd.setMediaType(MediaType.IMAGE);
        cmd.setFileName("../unsafe/photo.png");
        cmd.setMimeType("application/octet-stream");
        cmd.setFileSize(pngPayload.length);
        cmd.setWidth(800);
        cmd.setHeight(600);

        MediaUploadPlanResult plan = mediaService.createUpload(cmd);
        assertThat(plan.getUploadMode()).isEqualTo("PUT");
        assertThat(plan.getUploadUrl()).isNotBlank();

        localProvider.executePut(LocalObjectStorageProvider.extractTokenFromUrl(plan.getUploadUrl()), pngPayload);

        MediaCompleteUploadResult completed = mediaService.completeUpload(null, "alice", plan.getUploadId(), List.of());
        assertThat(completed.getMedia().getStatus()).isEqualTo(MediaObjectStatus.AVAILABLE);
        assertThat(completed.getMedia().getMimeType()).isEqualTo("image/png");
        assertThat(completed.getMedia().getFileName()).isEqualTo("photo.png");
        assertThat(completed.getAttachmentToken()).isNotBlank();

        AttachmentTokenClaims verified = tokenSigner.verifyForSend(
                completed.getAttachmentToken(), "alice", plan.getMediaId(), ContentType.IMAGE);
        assertThat(verified.tenantId()).isEqualTo("default");

        // 幂等重复完成应返回一致结果，不报错。
        MediaCompleteUploadResult replayed = mediaService.completeUpload(null, "alice", plan.getUploadId(), List.of());
        assertThat(replayed.getMedia().getMediaId()).isEqualTo(plan.getMediaId());
        assertThat(replayed.getMedia().getStatus()).isEqualTo(MediaObjectStatus.AVAILABLE);

        // 本人下载放行，非本人被拒绝。
        MediaDownloadGrantResult ownerGrant = mediaService.createDownloadGrant(null, "alice", plan.getMediaId());
        assertThat(ownerGrant.isAllowed()).isTrue();
        LocalObjectStorageProvider.LocalDownloadPayload downloaded = localProvider.executeGet(
                LocalObjectStorageProvider.extractTokenFromUrl(ownerGrant.getDownloadUrl()));
        assertThat(downloaded.content()).isEqualTo(pngPayload);
        assertThat(downloaded.contentDisposition()).isEqualTo("inline");

        List<MediaDownloadGrantResult> bobBatch = mediaService.createDownloadGrants(
                null, "bob", List.of(plan.getMediaId(), "med_missing"));
        assertThat(bobBatch).hasSize(2);
        assertThat(bobBatch.get(0).isAllowed()).isFalse();
        assertThat(bobBatch.get(0).getErrorCode()).isEqualTo(ErrorCode.MEDIA_ACCESS_DENIED.getCode());
        assertThat(bobBatch.get(1).isAllowed()).isFalse();
        assertThat(bobBatch.get(1).getErrorCode()).isEqualTo(ErrorCode.MEDIA_NOT_FOUND.getCode());
    }

    @Test
    void shouldRejectSpoofedHtmlUploadedAsImage() {
        byte[] html = "<html><script>alert(1)</script></html>".getBytes(StandardCharsets.UTF_8);
        mediaProperties.getUpload().setMultipartThresholdBytes(1024L);

        MediaCreateUploadCommand cmd = new MediaCreateUploadCommand();
        cmd.setOwnerId("alice");
        cmd.setMediaType(MediaType.IMAGE);
        cmd.setFileName("fake.jpg");
        cmd.setMimeType("image/jpeg");
        cmd.setFileSize(html.length);

        MediaUploadPlanResult plan = mediaService.createUpload(cmd);
        localProvider.executePut(LocalObjectStorageProvider.extractTokenFromUrl(plan.getUploadUrl()), html);

        assertThatThrownBy(() -> mediaService.completeUpload(null, "alice", plan.getUploadId(), List.of()))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.MEDIA_UPLOAD_INVALID);

        assertThat(mediaRepository.findObjectById(plan.getMediaId()).orElseThrow().getStatus())
                .isEqualTo(MediaObjectStatus.FAILED);
    }

    @Test
    void shouldSupportMultipartFileUploadAndForceAttachmentDisposition() {
        byte[] part1 = "%PDF-1.7\n1234567".getBytes(StandardCharsets.UTF_8);
        byte[] part2 = "890-tail-content".getBytes(StandardCharsets.UTF_8);
        byte[] expected = new byte[part1.length + part2.length];
        System.arraycopy(part1, 0, expected, 0, part1.length);
        System.arraycopy(part2, 0, expected, part1.length, part2.length);

        MediaCreateUploadCommand cmd = new MediaCreateUploadCommand();
        cmd.setOwnerId("alice");
        cmd.setMediaType(MediaType.FILE);
        cmd.setFileName("design spec.pdf");
        cmd.setMimeType("application/octet-stream");
        cmd.setFileSize(expected.length);

        MediaUploadPlanResult plan = mediaService.createUpload(cmd);
        assertThat(plan.getUploadMode()).isEqualTo("MULTIPART");
        assertThat(plan.getTotalParts()).isGreaterThanOrEqualTo(2);

        List<MediaUploadPartGrant> partGrants = mediaService.createUploadPartGrants(
                null, "alice", plan.getUploadId(), List.of(1, 2));
        String etag1 = localProvider.executePutPart(
                LocalObjectStorageProvider.extractTokenFromUrl(partGrants.get(0).getUploadUrl()), part1);
        String etag2 = localProvider.executePutPart(
                LocalObjectStorageProvider.extractTokenFromUrl(partGrants.get(1).getUploadUrl()), part2);

        MediaCompletedPartInput c1 = new MediaCompletedPartInput();
        c1.setPartNumber(1);
        c1.setEtag(etag1);
        MediaCompletedPartInput c2 = new MediaCompletedPartInput();
        c2.setPartNumber(2);
        c2.setEtag(etag2);

        MediaCompleteUploadResult completed = mediaService.completeUpload(
                null, "alice", plan.getUploadId(), List.of(c2, c1));
        assertThat(completed.getMedia().getMimeType()).isEqualTo("application/pdf");
        assertThat(completed.getMedia().getFileSize()).isEqualTo(expected.length);

        MediaDownloadGrantResult grant = mediaService.createDownloadGrant(null, "alice", plan.getMediaId());
        LocalObjectStorageProvider.LocalDownloadPayload payload = localProvider.executeGet(
                LocalObjectStorageProvider.extractTokenFromUrl(grant.getDownloadUrl()));
        assertThat(payload.content()).isEqualTo(expected);
        assertThat(payload.contentDisposition()).startsWith("attachment; filename*=UTF-8''");
    }

    @Test
    void shouldExpireStaleSessionsAndPurgeOrphanObjects() {
        MediaCreateUploadCommand cmd = new MediaCreateUploadCommand();
        cmd.setOwnerId("alice");
        cmd.setMediaType(MediaType.FILE);
        cmd.setFileName("orphan.bin");
        cmd.setFileSize(32L);

        MediaUploadPlanResult plan = mediaService.createUpload(cmd);
        MediaUploadSession session = mediaRepository.findUploadSessionById(plan.getUploadId()).orElseThrow();
        long futureMs = session.getExpiresAt() + 1_000L;

        int expired = cleanupService.expireOpenUploadSessions(futureMs);
        assertThat(expired).isEqualTo(1);
        assertThat(mediaRepository.findUploadSessionById(plan.getUploadId()).orElseThrow().getStatus())
                .isEqualTo(MediaUploadSessionStatus.EXPIRED);
        assertThat(mediaRepository.findObjectById(plan.getMediaId()).orElseThrow().getStatus())
                .isEqualTo(MediaObjectStatus.EXPIRED);

        long afterGraceMs = futureMs + mediaProperties.getCleanup().getUnreferencedGraceSeconds() * 1000L + 10_000L;
        int purged = cleanupService.purgeExpiredOrFailedObjects(afterGraceMs);
        assertThat(purged).isEqualTo(1);
        assertThat(mediaRepository.findObjectById(plan.getMediaId()).orElseThrow().getStatus())
                .isEqualTo(MediaObjectStatus.DELETED);
    }

    @Test
    void shouldRouteAvatarToIndependentBucketByDefaultWhileKeepingChatImagesInPrimaryBucket() {
        byte[] pngBytes = new byte[]{
                (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4
        };

        MediaCreateUploadCommand avatarCmd = new MediaCreateUploadCommand();
        avatarCmd.setOwnerId("alice");
        avatarCmd.setMediaType(MediaType.AVATAR);
        avatarCmd.setFileName("avatar.png");
        avatarCmd.setMimeType("image/png");
        avatarCmd.setFileSize(pngBytes.length);

        MediaUploadPlanResult avatarPlan = mediaService.createUpload(avatarCmd);
        MediaObject avatarObj = mediaRepository.findObjectById(avatarPlan.getMediaId()).orElseThrow();
        assertThat(avatarObj.getStorageProfile()).isEqualTo("primary");
        assertThat(avatarObj.getBucket()).isEqualTo("cheeseim-avatar");

        localProvider.executePut(LocalObjectStorageProvider.extractTokenFromUrl(avatarPlan.getUploadUrl()), pngBytes);
        MediaCompleteUploadResult completed = mediaService.completeUpload(null, "alice", avatarPlan.getUploadId(), List.of());
        assertThat(completed.getAttachmentToken()).isNull();
        assertThat(completed.getMedia().getStatus()).isEqualTo(MediaObjectStatus.AVAILABLE);

        MediaDownloadGrantResult downloadGrant = mediaService.createDownloadGrant(null, "bob", avatarPlan.getMediaId());
        LocalObjectStorageProvider.LocalDownloadPayload payload = localProvider.executeGet(
                LocalObjectStorageProvider.extractTokenFromUrl(downloadGrant.getDownloadUrl()));
        assertThat(payload.content()).isEqualTo(pngBytes);
        assertThat(payload.contentDisposition()).isEqualTo("inline");

        MediaCreateUploadCommand imageCmd = new MediaCreateUploadCommand();
        imageCmd.setOwnerId("alice");
        imageCmd.setMediaType(MediaType.IMAGE);
        imageCmd.setFileName("chat.png");
        imageCmd.setMimeType("image/png");
        imageCmd.setFileSize(pngBytes.length);

        MediaUploadPlanResult imagePlan = mediaService.createUpload(imageCmd);
        MediaObject imageObj = mediaRepository.findObjectById(imagePlan.getMediaId()).orElseThrow();
        assertThat(imageObj.getBucket()).isEqualTo("cheeseim-media");
    }

    @Test
    void shouldSupportDedicatedAvatarProfileAndPublicCdnBaseUrlWithoutExposingPrivateAttachments() {
        ObjectStorageProperties multiProps = new ObjectStorageProperties();
        multiProps.setDefaultProfile("primary");

        ObjectStorageProviderProperties primaryCfg = new ObjectStorageProviderProperties();
        primaryCfg.setProvider("local");
        primaryCfg.setBucket("cheeseim-media");
        primaryCfg.setRootPath(tempDir.resolve("primary").toString());
        primaryCfg.setTransferTokenSecret(LOCAL_TRANSFER_SECRET);

        ObjectStorageProviderProperties avatarCfg = new ObjectStorageProviderProperties();
        avatarCfg.setProvider("local");
        avatarCfg.setBucket("prod-avatars");
        avatarCfg.setRootPath(tempDir.resolve("avatar").toString());
        avatarCfg.setTransferTokenSecret(LOCAL_TRANSFER_SECRET);

        multiProps.setProviders(Map.of("primary", primaryCfg, "avatar", avatarCfg));
        ObjectStorageProviderRegistry multiRegistry = ObjectStorageProviderRegistry.fromProperties(
                multiProps, List.of(new LocalObjectStorageProviderFactory(new ObjectMapper())));

        MediaProperties dedicatedMediaProps = new MediaProperties();
        dedicatedMediaProps.getStorage().setProfileByType(Map.of(MediaType.AVATAR, "avatar"));
        dedicatedMediaProps.getStorage().setAvatarPublicBaseUrl("https://avatar-cdn.cheeseim.com/");

        MediaAccessAuthorizer allowAll = (tenantId, userId, objs) -> {
            Map<String, Boolean> map = new LinkedHashMap<>();
            for (MediaObject obj : objs) {
                map.put(obj.getMediaId(), true);
            }
            return map;
        };

        MediaServiceImpl dedicatedService = new MediaServiceImpl(
                mediaRepository,
                Runnable::run,
                multiRegistry,
                multiProps,
                dedicatedMediaProps,
                new MagicBytesDetector(),
                tokenSigner,
                allowAll,
                null,
                new SimpleMeterRegistry());

        byte[] pngBytes = new byte[]{
                (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
                0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52
        };

        MediaCreateUploadCommand avatarCmd = new MediaCreateUploadCommand();
        avatarCmd.setOwnerId("alice");
        avatarCmd.setMediaType(MediaType.AVATAR);
        avatarCmd.setFileName("face.png");
        avatarCmd.setMimeType("image/png");
        avatarCmd.setFileSize(pngBytes.length);

        MediaUploadPlanResult avatarPlan = dedicatedService.createUpload(avatarCmd);
        MediaObject avatarObj = mediaRepository.findObjectById(avatarPlan.getMediaId()).orElseThrow();
        assertThat(avatarObj.getStorageProfile()).isEqualTo("avatar");
        assertThat(avatarObj.getBucket()).isEqualTo("prod-avatars");

        LocalObjectStorageProvider avatarProvider = (LocalObjectStorageProvider) multiRegistry.getProvider("avatar");
        avatarProvider.executePut(LocalObjectStorageProvider.extractTokenFromUrl(avatarPlan.getUploadUrl()), pngBytes);
        dedicatedService.completeUpload(null, "alice", avatarPlan.getUploadId(), List.of());

        MediaDownloadGrantResult avatarGrant = dedicatedService.createDownloadGrant(null, "bob", avatarPlan.getMediaId());
        assertThat(avatarGrant.getDownloadUrl())
                .isEqualTo("https://avatar-cdn.cheeseim.com/" + avatarObj.getObjectKey());

        MediaCreateUploadCommand imgCmd = new MediaCreateUploadCommand();
        imgCmd.setOwnerId("alice");
        imgCmd.setMediaType(MediaType.IMAGE);
        imgCmd.setFileName("private.png");
        imgCmd.setMimeType("image/png");
        imgCmd.setFileSize(pngBytes.length);

        MediaUploadPlanResult imgPlan = dedicatedService.createUpload(imgCmd);
        MediaObject imgObj = mediaRepository.findObjectById(imgPlan.getMediaId()).orElseThrow();
        assertThat(imgObj.getStorageProfile()).isEqualTo("primary");
        assertThat(imgObj.getBucket()).isEqualTo("cheeseim-media");

        LocalObjectStorageProvider primaryProvider = (LocalObjectStorageProvider) multiRegistry.getProvider("primary");
        primaryProvider.executePut(LocalObjectStorageProvider.extractTokenFromUrl(imgPlan.getUploadUrl()), pngBytes);
        dedicatedService.completeUpload(null, "alice", imgPlan.getUploadId(), List.of());

        MediaDownloadGrantResult imgGrant = dedicatedService.createDownloadGrant(null, "bob", imgPlan.getMediaId());
        assertThat(imgGrant.getDownloadUrl()).doesNotContain("avatar-cdn.cheeseim.com");
    }

    @Test
    void shouldFailFastWhenConfiguredMediaTypeProfileIsUnregistered() {
        MediaProperties invalidProps = new MediaProperties();
        invalidProps.getStorage().setProfileByType(Map.of(MediaType.AVATAR, "nonexistent-avatar-profile"));

        ObjectStorageProperties osProps = new ObjectStorageProperties();
        osProps.setDefaultProfile("primary");
        ObjectStorageProviderProperties localCfg = new ObjectStorageProviderProperties();
        localCfg.setProvider("local");
        localCfg.setBucket("cheeseim-media");
        localCfg.setRootPath(tempDir.toString());
        localCfg.setTransferTokenSecret(LOCAL_TRANSFER_SECRET);
        osProps.setProviders(Map.of("primary", localCfg));
        ObjectStorageProviderRegistry registry = ObjectStorageProviderRegistry.fromProperties(
                osProps, List.of(new LocalObjectStorageProviderFactory(new ObjectMapper())));

        assertThatThrownBy(() -> new MediaServiceImpl(
                mediaRepository,
                Runnable::run,
                registry,
                osProps,
                invalidProps,
                new MagicBytesDetector(),
                tokenSigner,
                (tenantId, userId, objs) -> Map.of(),
                null,
                new SimpleMeterRegistry()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("nonexistent-avatar-profile");
    }

    @Test
    void batchDownloadShouldNotLeakStorageExceptionTextAndShouldFailClosedOnNullAuthMap() {
        byte[] pngBytes = new byte[]{
                (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4
        };

        MediaCreateUploadCommand cmd1 = new MediaCreateUploadCommand();
        cmd1.setOwnerId("alice");
        cmd1.setMediaType(MediaType.IMAGE);
        cmd1.setFileName("ok.png");
        cmd1.setMimeType("image/png");
        cmd1.setFileSize(pngBytes.length);
        MediaUploadPlanResult planOk = mediaService.createUpload(cmd1);
        localProvider.executePut(LocalObjectStorageProvider.extractTokenFromUrl(planOk.getUploadUrl()), pngBytes);
        mediaService.completeUpload(null, "alice", planOk.getUploadId(), List.of());

        MediaCreateUploadCommand cmd2 = new MediaCreateUploadCommand();
        cmd2.setOwnerId("alice");
        cmd2.setMediaType(MediaType.IMAGE);
        cmd2.setFileName("broken-storage.png");
        cmd2.setMimeType("image/png");
        cmd2.setFileSize(pngBytes.length);
        MediaUploadPlanResult planErr = mediaService.createUpload(cmd2);
        localProvider.executePut(LocalObjectStorageProvider.extractTokenFromUrl(planErr.getUploadUrl()), pngBytes);
        mediaService.completeUpload(null, "alice", planErr.getUploadId(), List.of());

        ObjectStorageProviderRegistry failingRegistry = mock(ObjectStorageProviderRegistry.class);
        when(failingRegistry.hasProfile(any())).thenReturn(true);
        when(failingRegistry.getDefaultProfile()).thenReturn("primary");
        ObjectStorageProperties osProps = new ObjectStorageProperties();
        osProps.setDefaultProfile("primary");
        ObjectStorageProvider conditionalProvider = mock(ObjectStorageProvider.class);
        when(conditionalProvider.createDownloadGrant(any())).thenAnswer(invocation -> {
            com.cheeseocean.im.common.core.objectstorage.model.DownloadRequest req = invocation.getArgument(0);
            if (req.objectKey().key().contains(planErr.getMediaId())) {
                throw new ObjectStorageException(
                        ObjectStorageErrorCode.IO_ERROR,
                        "s3://secret-bucket/internal-endpoint-10.0.0.1");
            }
            return localProvider.createDownloadGrant(req);
        });
        when(failingRegistry.getProvider("primary")).thenReturn(conditionalProvider);

        MediaServiceImpl isolatedService = new MediaServiceImpl(
                mediaRepository,
                Runnable::run,
                failingRegistry,
                osProps,
                mediaProperties,
                new MagicBytesDetector(),
                tokenSigner,
                (tenantId, userId, objs) -> {
                    Map<String, Boolean> map = new LinkedHashMap<>();
                    for (MediaObject obj : objs) {
                        map.put(obj.getMediaId(), true);
                    }
                    return map;
                },
                null,
                new SimpleMeterRegistry());

        List<MediaDownloadGrantResult> grants = isolatedService.createDownloadGrants(
                null, "alice", List.of(planOk.getMediaId(), planErr.getMediaId(), "med_missing"));
        assertThat(grants).hasSize(3);
        assertThat(grants.get(0).isAllowed()).isTrue();
        assertThat(grants.get(0).getDownloadUrl()).isNotBlank();
        assertThat(grants.get(1).isAllowed()).isFalse();
        assertThat(grants.get(1).getErrorCode()).isEqualTo(ErrorCode.MEDIA_STORAGE_ERROR.getCode());
        assertThat(grants.get(1).getDownloadUrl()).isNull();
        assertThat(grants.get(2).isAllowed()).isFalse();
        assertThat(grants.get(2).getErrorCode()).isEqualTo(ErrorCode.MEDIA_NOT_FOUND.getCode());
        assertThat(grants.get(2).getDownloadUrl()).isNull();

        MediaServiceImpl nullAuthService = new MediaServiceImpl(
                mediaRepository,
                Runnable::run,
                failingRegistry,
                osProps,
                mediaProperties,
                new MagicBytesDetector(),
                tokenSigner,
                (tenantId, userId, objs) -> null,
                null,
                new SimpleMeterRegistry());

        List<MediaDownloadGrantResult> deniedOnNullMap = nullAuthService.createDownloadGrants(
                null, "alice", List.of(planOk.getMediaId()));
        assertThat(deniedOnNullMap).hasSize(1);
        assertThat(deniedOnNullMap.get(0).isAllowed()).isFalse();
        assertThat(deniedOnNullMap.get(0).getErrorCode()).isEqualTo(ErrorCode.MEDIA_ACCESS_DENIED.getCode());
        assertThat(deniedOnNullMap.get(0).getDownloadUrl()).isNull();
    }
}
