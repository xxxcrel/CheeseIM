package com.cheeseocean.im.common.core.business.model;

import com.cheeseocean.im.common.api.media.MediaObjectStatus;
import com.cheeseocean.im.common.api.media.MediaType;
import lombok.Data;

/**
 * 物理媒体对象领域模型（主物理位置归口本模型，不依赖具体存储框架类型）。
 *
 * @author xxxcrel
 */
@Data
public class MediaObject {

    private String mediaId;
    private String tenantId;
    private String ownerId;
    private MediaType mediaType;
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
    private MediaObjectStatus status;
    private long createdAt;
    private long updatedAt;
}
