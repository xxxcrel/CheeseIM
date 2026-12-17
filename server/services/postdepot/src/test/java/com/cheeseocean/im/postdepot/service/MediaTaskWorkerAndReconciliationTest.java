package com.cheeseocean.im.postdepot.service;

import com.cheeseocean.im.common.api.media.MediaCompleteUploadResult;
import com.cheeseocean.im.common.api.media.MediaCreateUploadCommand;
import com.cheeseocean.im.common.api.media.MediaDownloadGrantResult;
import com.cheeseocean.im.common.api.media.MediaObjectInfo;
import com.cheeseocean.im.common.api.media.MediaObjectStatus;
import com.cheeseocean.im.common.api.media.MediaTaskStatus;
import com.cheeseocean.im.common.api.media.MediaTaskType;
import com.cheeseocean.im.common.api.media.MediaType;
import com.cheeseocean.im.common.api.media.MediaUploadPlanResult;
import com.cheeseocean.im.common.api.media.MediaVariantStatus;
import com.cheeseocean.im.common.api.media.MediaVariantType;
import com.cheeseocean.im.common.api.message.AttachmentAccessInfo;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.core.business.model.MediaObject;
import com.cheeseocean.im.common.core.business.model.MediaTask;
import com.cheeseocean.im.common.core.business.model.MediaVariant;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProperties;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProviderProperties;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProviderRegistry;
import com.cheeseocean.im.common.core.objectstorage.model.ObjectKey;
import com.cheeseocean.im.common.core.objectstorage.token.AttachmentTokenProperties;
import com.cheeseocean.im.common.core.objectstorage.token.AttachmentTokenSigner;
import com.cheeseocean.im.common.core.store.lock.DistributedLeaseLock;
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

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MediaTaskWorkerAndReconciliationTest {

    private static final String TOKEN_SECRET = "cheeseim-phase5-attachment-token-secret-32bytes!";
    private static final String LOCAL_TRANSFER_SECRET = "cheeseim-phase5-local-transfer-secret-32bytes-ok";

    @TempDir
    Path tempDir;

    private Connection connection;
    private JdbcMediaRepository mediaRepository;
    private LocalObjectStorageProvider localProvider;
    private ObjectStorageProviderRegistry registry;
    private MediaProperties mediaProperties;
    private SimpleMeterRegistry meterRegistry;
    private MediaTaskWorkerService workerService;
    private MediaServiceImpl mediaService;
    private MediaOrphanCleanupService cleanupService;

    @BeforeEach
    void setUp() throws Exception {
        String dbName = "media_p5_" + UUID.randomUUID().toString().replace("-", "");
        this.connection = DriverManager.getConnection(
                "jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE", "sa", "");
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

        this.registry = ObjectStorageProviderRegistry.fromProperties(
                osProps, List.of(new LocalObjectStorageProviderFactory(new ObjectMapper())));
        this.localProvider = (LocalObjectStorageProvider) registry.getDefaultProvider();

        this.mediaProperties = new MediaProperties();
        this.mediaProperties.getWorker().setMaxRetries(2);
        this.mediaProperties.getWorker().setBaseRetryBackoffMs(1_000L);
        this.mediaProperties.getWorker().setThumbnailMaxDimension(320);

        this.meterRegistry = new SimpleMeterRegistry();
        this.workerService = new MediaTaskWorkerService(
                mediaRepository, registry, mediaProperties, new ImageThumbnailGenerator(), meterRegistry, "worker-1");

        AttachmentTokenProperties tokenProps = new AttachmentTokenProperties();
        tokenProps.setSecret(TOKEN_SECRET);
        AttachmentTokenSigner tokenSigner = new AttachmentTokenSigner(tokenProps);

        MediaAccessAuthorizer allowAll = (tenantId, userId, objs) -> {
            Map<String, Boolean> map = new LinkedHashMap<>();
            for (MediaObject obj : objs) {
                map.put(obj.getMediaId(), true);
            }
            return map;
        };

        this.mediaService = new MediaServiceImpl(
                mediaRepository,
                Runnable::run,
                registry,
                osProps,
                mediaProperties,
                new MagicBytesDetector(),
                tokenSigner,
                allowAll,
                workerService,
                meterRegistry);
        this.cleanupService = new MediaOrphanCleanupService(mediaRepository, registry, mediaProperties);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (connection != null) {
            connection.close();
        }
    }

    @Test
    void shouldGenerateThumbnailVariantAsynchronouslyAndFallbackGracefullyBeforeReady() throws Exception {
        byte[] largePng = createPngBytes(800, 400);

        MediaCreateUploadCommand cmd = new MediaCreateUploadCommand();
        cmd.setOwnerId("alice");
        cmd.setMediaType(MediaType.IMAGE);
        cmd.setFileName("banner.png");
        cmd.setMimeType("image/png");
        cmd.setFileSize(largePng.length);

        MediaUploadPlanResult plan = mediaService.createUpload(cmd);
        localProvider.executePut(LocalObjectStorageProvider.extractTokenFromUrl(plan.getUploadUrl()), largePng);
        MediaCompleteUploadResult completed = mediaService.completeUpload(null, "alice", plan.getUploadId(), List.of());
        assertThat(completed.getMedia().getStatus()).isEqualTo(MediaObjectStatus.AVAILABLE);

        // 任务尚未执行前，请求 THUMBNAIL 下载应平滑回退至原图，不报错。
        MediaDownloadGrantResult fallbackGrant = mediaService.createDownloadGrant(
                null, "bob", plan.getMediaId(), MediaVariantType.THUMBNAIL);
        byte[] fallbackBytes = localProvider.executeGet(
                LocalObjectStorageProvider.extractTokenFromUrl(fallbackGrant.getDownloadUrl())).content();
        assertThat(fallbackBytes).isEqualTo(largePng);

        // 异步 Worker 认领并执行缩略图生成任务。
        int processed = workerService.processDueTasks(System.currentTimeMillis() + 1_000L);
        assertThat(processed).isEqualTo(1);

        MediaTask task = mediaRepository.findTaskByMediaIdAndType(plan.getMediaId(), MediaTaskType.IMAGE_THUMBNAIL)
                .orElseThrow();
        assertThat(task.getStatus()).isEqualTo(MediaTaskStatus.SUCCEEDED);

        MediaVariant variant = mediaRepository.findVariant(plan.getMediaId(), MediaVariantType.THUMBNAIL).orElseThrow();
        assertThat(variant.getStatus()).isEqualTo(MediaVariantStatus.AVAILABLE);
        assertThat(variant.getWidth()).isEqualTo(320);
        assertThat(variant.getHeight()).isEqualTo(160);

        // 原图未显式传宽高时，Worker 应自动回填真实宽高，且查询详情返回衍生版本列表。
        MediaObjectInfo info = mediaService.getMediaObject(null, "bob", plan.getMediaId());
        assertThat(info.getWidth()).isEqualTo(800);
        assertThat(info.getHeight()).isEqualTo(400);
        assertThat(info.getVariants()).hasSize(1);
        assertThat(info.getVariants().get(0).getVariantType()).isEqualTo(MediaVariantType.THUMBNAIL);

        // 再次请求 THUMBNAIL 下载应返回缩略图字节。
        MediaDownloadGrantResult thumbGrant = mediaService.createDownloadGrant(
                null, "bob", plan.getMediaId(), MediaVariantType.THUMBNAIL);
        byte[] thumbBytes = localProvider.executeGet(
                LocalObjectStorageProvider.extractTokenFromUrl(thumbGrant.getDownloadUrl())).content();
        BufferedImage decodedThumb = ImageIO.read(new ByteArrayInputStream(thumbBytes));
        assertThat(decodedThumb.getWidth()).isEqualTo(320);
        assertThat(decodedThumb.getHeight()).isEqualTo(160);
        assertThat(meterRegistry.counter("cheeseim_media_task_total",
                "task_type", "image_thumbnail", "result", "succeeded").count()).isEqualTo(1.0);
    }

    @Test
    void shouldRetryWithExponentialBackoffAndConvergeToDeadWithoutBreakingOriginalMedia() {
        byte[] corruptPng = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x01};

        MediaCreateUploadCommand cmd = new MediaCreateUploadCommand();
        cmd.setOwnerId("alice");
        cmd.setMediaType(MediaType.IMAGE);
        cmd.setFileName("broken.png");
        cmd.setMimeType("image/png");
        cmd.setFileSize(corruptPng.length);

        MediaUploadPlanResult plan = mediaService.createUpload(cmd);
        localProvider.executePut(LocalObjectStorageProvider.extractTokenFromUrl(plan.getUploadUrl()), corruptPng);
        mediaService.completeUpload(null, "alice", plan.getUploadId(), List.of());

        long t1 = System.currentTimeMillis() + 500L;
        assertThat(workerService.processDueTasks(t1)).isEqualTo(1);
        MediaTask afterFirstFail = mediaRepository.findTaskByMediaIdAndType(
                plan.getMediaId(), MediaTaskType.IMAGE_THUMBNAIL).orElseThrow();
        assertThat(afterFirstFail.getStatus()).isEqualTo(MediaTaskStatus.FAILED);
        assertThat(afterFirstFail.getRetryCount()).isEqualTo(1);
        assertThat(afterFirstFail.getNextRetryAt()).isGreaterThan(t1);

        // 未到退避时间点不被重复认领。
        assertThat(workerService.processDueTasks(t1 + 200L)).isZero();

        // 达到退避时间点后第二次失败，耗尽 maxRetries=2 收敛至 DEAD。
        long t2 = afterFirstFail.getNextRetryAt() + 10L;
        assertThat(workerService.processDueTasks(t2)).isEqualTo(1);
        MediaTask afterSecondFail = mediaRepository.findTaskByMediaIdAndType(
                plan.getMediaId(), MediaTaskType.IMAGE_THUMBNAIL).orElseThrow();
        assertThat(afterSecondFail.getStatus()).isEqualTo(MediaTaskStatus.DEAD);
        assertThat(afterSecondFail.getLastError()).isNotBlank();

        // 原媒体对象状态与下载不受异步处理失败影响。
        assertThat(mediaRepository.findObjectById(plan.getMediaId()).orElseThrow().getStatus())
                .isEqualTo(MediaObjectStatus.AVAILABLE);
    }

    @Test
    void shouldDetectStorageDriftAndPurgeOnlyUnreferencedChatAttachmentsWhilePreservingAvatars() throws Exception {
        byte[] png = createPngBytes(120, 120);

        // 1. 聊天图片（未绑定任何消息）
        MediaUploadPlanResult unreferencedImg = uploadAndComplete("alice", MediaType.IMAGE, "orphan.png", png);
        // 2. 聊天图片（已绑定消息）
        MediaUploadPlanResult referencedImg = uploadAndComplete("alice", MediaType.IMAGE, "sent.png", png);
        // 3. 头像（在独立 cheeseim-avatar Bucket，永不因“未绑定消息”被误清）
        MediaUploadPlanResult avatar = uploadAndComplete("alice", MediaType.AVATAR, "avatar.png", png);

        // 先生成缩略图，验证孤儿清理会同步清理缩略图衍生对象。
        assertThat(workerService.processDueTasks(System.currentTimeMillis() + 500L)).isEqualTo(3);

        // 模拟 referencedImg 的物理对象被意外丢失，验证对账服务能够检出漂移。
        MediaObject refObj = mediaRepository.findObjectById(referencedImg.getMediaId()).orElseThrow();
        localProvider.deleteObject(new ObjectKey(refObj.getBucket(), refObj.getObjectKey()));

        MessageHistoryQueryService historyQueryService = mock(MessageHistoryQueryService.class);
        AttachmentAccessInfo refInfo = new AttachmentAccessInfo();
        refInfo.setAttachmentId(referencedImg.getMediaId());
        refInfo.setConversationId("s:alice:bob");
        when(historyQueryService.findAttachmentAccessInfos(anyCollection()))
                .thenReturn(Map.of(referencedImg.getMediaId(), refInfo));

        MediaReconciliationService reconciliationService = new MediaReconciliationService(
                mediaRepository, registry, historyQueryService, mediaProperties, meterRegistry);

        long futureMs = System.currentTimeMillis() + 10_000L;
        MediaReconciliationService.ReconciliationSummary summary = reconciliationService.reconcileAvailableObjects(futureMs);
        assertThat(summary.scanned()).isEqualTo(3);
        assertThat(summary.missingObjects()).isEqualTo(1);
        assertThat(summary.missingMediaIds()).containsExactly(referencedImg.getMediaId());

        // 超过宽限期后执行未引用聊天附件清理：仅清理 unreferencedImg（含缩略图），保留 referencedImg 与 avatar。
        long afterGraceMs = futureMs + mediaProperties.getCleanup().getUnreferencedGraceSeconds() * 1000L + 10_000L;
        int purged = reconciliationService.purgeUnreferencedChatAttachments(afterGraceMs);
        assertThat(purged).isEqualTo(1);
        assertThat(mediaRepository.findObjectById(unreferencedImg.getMediaId()).orElseThrow().getStatus())
                .isEqualTo(MediaObjectStatus.DELETED);
        assertThat(mediaRepository.findVariant(unreferencedImg.getMediaId(), MediaVariantType.THUMBNAIL)
                .orElseThrow().getStatus()).isEqualTo(MediaVariantStatus.DELETED);
        assertThat(mediaRepository.findObjectById(referencedImg.getMediaId()).orElseThrow().getStatus())
                .isEqualTo(MediaObjectStatus.AVAILABLE);
        assertThat(mediaRepository.findObjectById(avatar.getMediaId()).orElseThrow().getStatus())
                .isEqualTo(MediaObjectStatus.AVAILABLE);

        // 验证后台调度器正确使用分布式租约锁。
        DistributedLeaseLock lock = mock(DistributedLeaseLock.class);
        when(lock.tryAcquire(anyString(), anyLong())).thenReturn(Optional.of("lease-token-1"));
        MediaBackgroundScheduler scheduler = new MediaBackgroundScheduler(
                workerService, cleanupService, reconciliationService, mediaProperties, lock);
        scheduler.runReconciliation();
        verify(lock).release("im:media:reconcile:lock", "lease-token-1");
    }

    private MediaUploadPlanResult uploadAndComplete(String ownerId, MediaType type, String name, byte[] bytes) {
        MediaCreateUploadCommand cmd = new MediaCreateUploadCommand();
        cmd.setOwnerId(ownerId);
        cmd.setMediaType(type);
        cmd.setFileName(name);
        cmd.setMimeType("image/png");
        cmd.setFileSize(bytes.length);
        MediaUploadPlanResult plan = mediaService.createUpload(cmd);
        localProvider.executePut(LocalObjectStorageProvider.extractTokenFromUrl(plan.getUploadUrl()), bytes);
        mediaService.completeUpload(null, ownerId, plan.getUploadId(), List.of());
        return plan;
    }

    private static byte[] createPngBytes(int width, int height) throws Exception {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setColor(new Color(45, 130, 220, 220));
            g.fillRect(0, 0, width, height);
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }
}
