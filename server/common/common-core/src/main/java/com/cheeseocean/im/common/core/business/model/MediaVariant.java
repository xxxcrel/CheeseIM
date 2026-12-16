package com.cheeseocean.im.common.core.business.model;

import com.cheeseocean.im.common.api.media.MediaVariantStatus;
import com.cheeseocean.im.common.api.media.MediaVariantType;
import lombok.Data;

/**
 * 媒体衍生版本（缩略图/视频封面）领域实体，不依赖任何持久化框架类型。
 *
 * @author xxxcrel
 */
@Data
public class MediaVariant {

    private String variantId;
    private String mediaId;
    private String tenantId;
    private MediaVariantType variantType;
    private String storageProfile;
    private String bucket;
    private String objectKey;
    private String mimeType;
    private long fileSize;
    private Integer width;
    private Integer height;
    private MediaVariantStatus status;
    private long createdAt;
    private long updatedAt;
}
