package com.cheeseocean.im.storage.mongo.business.document;

import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.CompoundIndexes;
import org.springframework.data.mongodb.core.mapping.Document;

/**
 * 异步媒体处理任务 MongoDB 文档。
 *
 * @author xxxcrel
 */
@Data
@Document("media_task")
@CompoundIndexes({
        @CompoundIndex(name = "uq_media_task_media_type", def = "{'mediaId': 1, 'taskType': 1}", unique = true),
        @CompoundIndex(name = "idx_media_task_status_next_retry", def = "{'status': 1, 'nextRetryAt': 1}"),
        @CompoundIndex(name = "idx_media_task_status_lease", def = "{'status': 1, 'leaseExpiresAt': 1}")
})
public class MediaTaskDoc {

    @Id
    private String taskId;
    private String mediaId;
    private String tenantId;
    private String taskType;
    private String status;
    private int retryCount;
    private int maxRetries;
    private long nextRetryAt;
    private String leaseOwner;
    private long leaseExpiresAt;
    private String lastError;
    private long createdAt;
    private long updatedAt;
}
