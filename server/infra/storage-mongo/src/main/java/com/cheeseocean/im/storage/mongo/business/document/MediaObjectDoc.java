package com.cheeseocean.im.storage.mongo.business.document;

import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.CompoundIndexes;
import org.springframework.data.mongodb.core.mapping.Document;

/**
 * 物理媒体对象 MongoDB 文档。
 *
 * @author xxxcrel
 */
@Data
@Document("media_object")
@CompoundIndexes({
        @CompoundIndex(name = "idx_media_tenant_owner_created", def = "{'tenantId': 1, 'ownerId': 1, 'createdAt': -1}"),
        @CompoundIndex(name = "idx_media_status_updated", def = "{'status': 1, 'updatedAt': 1}")
})
public class MediaObjectDoc {

    @Id
    private String mediaId;
    private String tenantId;
    private String ownerId;
    private String mediaType;
    private String fileName;
    private String mimeType;
    private long fileSize;
    private String checksum;
    private Integer width;
    private Integer height;
    private Integer durationMs;
    private String storageProfile;
    private String bucket;
    private String objectKey;
    private String status;
    private long createdAt;
    private long updatedAt;
}
