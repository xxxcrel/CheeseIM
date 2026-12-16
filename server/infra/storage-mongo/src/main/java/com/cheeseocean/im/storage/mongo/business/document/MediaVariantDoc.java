package com.cheeseocean.im.storage.mongo.business.document;

import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.CompoundIndexes;
import org.springframework.data.mongodb.core.mapping.Document;

/**
 * 媒体衍生版本（缩略图/视频封面）MongoDB 文档。
 *
 * @author xxxcrel
 */
@Data
@Document("media_variant")
@CompoundIndexes({
        @CompoundIndex(name = "uq_media_variant_media_type", def = "{'mediaId': 1, 'variantType': 1}", unique = true),
        @CompoundIndex(name = "idx_media_variant_media_status", def = "{'mediaId': 1, 'status': 1}")
})
public class MediaVariantDoc {

    @Id
    private String variantId;
    private String mediaId;
    private String tenantId;
    private String variantType;
    private String storageProfile;
    private String bucket;
    private String objectKey;
    private String mimeType;
    private long fileSize;
    private Integer width;
    private Integer height;
    private String status;
    private long createdAt;
    private long updatedAt;
}
