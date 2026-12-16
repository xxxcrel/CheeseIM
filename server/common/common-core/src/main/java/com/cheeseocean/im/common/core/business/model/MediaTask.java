package com.cheeseocean.im.common.core.business.model;

import com.cheeseocean.im.common.api.media.MediaTaskStatus;
import com.cheeseocean.im.common.api.media.MediaTaskType;
import lombok.Data;

/**
 * 异步媒体处理任务领域实体，支持幂等入队、租约认领、指数退避重试与死信收敛。
 *
 * @author xxxcrel
 */
@Data
public class MediaTask {

    private String taskId;
    private String mediaId;
    private String tenantId;
    private MediaTaskType taskType;
    private MediaTaskStatus status;
    private int retryCount;
    private int maxRetries;
    private long nextRetryAt;
    private String leaseOwner;
    private long leaseExpiresAt;
    private String lastError;
    private long createdAt;
    private long updatedAt;
}
