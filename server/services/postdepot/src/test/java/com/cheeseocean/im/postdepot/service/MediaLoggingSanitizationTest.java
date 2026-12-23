package com.cheeseocean.im.postdepot.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.cheeseocean.im.common.api.media.MediaObjectStatus;
import com.cheeseocean.im.common.api.media.MediaTaskStatus;
import com.cheeseocean.im.common.api.media.MediaTaskType;
import com.cheeseocean.im.common.api.media.MediaType;
import com.cheeseocean.im.common.core.business.model.MediaObject;
import com.cheeseocean.im.common.core.business.model.MediaTask;
import com.cheeseocean.im.common.core.business.repository.MediaRepository;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageErrorCode;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageException;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProvider;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProviderRegistry;
import com.cheeseocean.im.postdepot.config.MediaProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * T10 验收：验证存储异常携带签名 URL 或凭据时，{@code MediaTaskWorkerService} 与 {@code MediaServiceImpl}
 * 不将异常原文或文件名写入任务失败详情与日志。
 *
 * @author xxxcrel
 */
class MediaLoggingSanitizationTest {

    private Logger postdepotLogger;
    private Level originalLevel;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void setUp() {
        postdepotLogger = (Logger) CommonLoggers.POSTDEPOT;
        originalLevel = postdepotLogger.getLevel();
        postdepotLogger.setLevel(Level.DEBUG);
        appender = new ListAppender<>();
        appender.start();
        postdepotLogger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        postdepotLogger.detachAppender(appender);
        postdepotLogger.setLevel(originalLevel);
    }

    @Test
    void storageFailureWithSignedUrlShouldNotLeakIntoTaskLastErrorOrLogs() {
        MediaRepository mediaRepository = mock(MediaRepository.class);
        ObjectStorageProviderRegistry registry = mock(ObjectStorageProviderRegistry.class);
        ObjectStorageProvider provider = mock(ObjectStorageProvider.class);
        when(registry.getProvider("default")).thenReturn(provider);

        MediaObject obj = new MediaObject();
        obj.setMediaId("med-1");
        obj.setMediaType(MediaType.IMAGE);
        obj.setStatus(MediaObjectStatus.AVAILABLE);
        obj.setStorageProfile("default");
        obj.setBucket("im-media");
        obj.setObjectKey("t/1.png");

        MediaTask task = new MediaTask();
        task.setTaskId("task-1");
        task.setMediaId("med-1");
        task.setTaskType(MediaTaskType.IMAGE_THUMBNAIL);
        task.setRetryCount(0);
        task.setMaxRetries(1);
        task.setStatus(MediaTaskStatus.PENDING);

        when(mediaRepository.claimDueTasks(anyLong(), anyString(), anyLong(), anyInt()))
                .thenReturn(List.of(task));
        when(mediaRepository.findObjectById("med-1")).thenReturn(Optional.of(obj));
        when(provider.readBytes(any(), anyInt())).thenThrow(new ObjectStorageException(
                ObjectStorageErrorCode.IO_ERROR,
                "https://minio.local/im-media/t/1.png?X-Amz-Signature=SENSITIVE_S3_SIGNATURE",
                new RuntimeException("SENSITIVE_S3_CREDENTIAL_DETAIL")));

        MediaProperties properties = new MediaProperties();
        MediaTaskWorkerService worker = new MediaTaskWorkerService(
                mediaRepository, registry, properties, new ImageThumbnailGenerator(), null, "worker-t10");

        worker.processDueTasks(System.currentTimeMillis());

        assertTrue(task.getLastError().contains("ObjectStorageException"));
        assertTrue(task.getLastError().contains("IO_ERROR"));
        assertFalse(task.getLastError().contains("SENSITIVE_S3_SIGNATURE"));
        assertFalse(task.getLastError().contains("SENSITIVE_S3_CREDENTIAL_DETAIL"));

        for (ILoggingEvent event : appender.list) {
            String msg = event.getFormattedMessage();
            assertFalse(msg.contains("SENSITIVE_S3_SIGNATURE"), msg);
            assertFalse(msg.contains("SENSITIVE_S3_CREDENTIAL_DETAIL"), msg);
        }
    }
}
