package com.cheeseocean.im.common.core.business.model;

import com.cheeseocean.im.common.api.media.MediaUploadSessionStatus;
import com.cheeseocean.im.common.core.objectstorage.UploadMode;
import lombok.Data;

/**
 * 媒体上传会话领域模型，记录内部 {@code providerUploadId} 与过期时间，不直接向客户端暴露。
 *
 * @author xxxcrel
 */
@Data
public class MediaUploadSession {

    private String uploadId;
    private String mediaId;
    private String tenantId;
    private String ownerId;
    private String providerUploadId;
    private UploadMode uploadMode;
    private long expectedSize;
    private String expectedChecksum;
    private long partSize;
    private MediaUploadSessionStatus status;
    private long expiresAt;
    private long createdAt;
    private long updatedAt;
}
