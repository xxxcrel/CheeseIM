package com.cheeseocean.im.common.api.media;

import lombok.Data;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * 对外可见的逻辑媒体对象信息，不包含物理存储细节（Bucket / ObjectKey / StorageProfile）。
 *
 * @author xxxcrel
 */
@Data
public class MediaObjectInfo implements Serializable {

    private static final long serialVersionUID = 1L;

    private String mediaId;
    private String ownerId;
    private MediaType mediaType;
    private String fileName;
    private String mimeType;
    private long fileSize;
    private String checksum;
    private Integer width;
    private Integer height;
    private Integer durationMs;
    private MediaObjectStatus status;
    private long createdAt;
    private long updatedAt;
    private List<MediaVariantInfo> variants = new ArrayList<>();
}
