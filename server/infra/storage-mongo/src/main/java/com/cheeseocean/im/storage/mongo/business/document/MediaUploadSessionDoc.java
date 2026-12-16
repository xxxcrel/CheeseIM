package com.cheeseocean.im.storage.mongo.business.document;

import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

/**
 * 媒体上传会话 MongoDB 文档。
 *
 * @author xxxcrel
 */
@Data
@Document("media_upload_session")
@CompoundIndex(name = "idx_media_upload_status_expires", def = "{'status': 1, 'expiresAt': 1}")
public class MediaUploadSessionDoc {

    @Id
    private String uploadId;
    @Indexed(unique = true)
    private String mediaId;
    private String tenantId;
    private String ownerId;
    private String providerUploadId;
    private String uploadMode;
    private long expectedSize;
    private String expectedChecksum;
    private long partSize;
    private String status;
    private long expiresAt;
    private long createdAt;
    private long updatedAt;
}
