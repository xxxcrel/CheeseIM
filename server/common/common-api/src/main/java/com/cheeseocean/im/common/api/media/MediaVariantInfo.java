package com.cheeseocean.im.common.api.media;

import lombok.Data;

import java.io.Serializable;

/**
 * 对外可见的媒体衍生版本描述（缩略图/视频封面），不暴露物理存储细节。
 *
 * @author xxxcrel
 */
@Data
public class MediaVariantInfo implements Serializable {

    private static final long serialVersionUID = 1L;

    private String variantId;
    private MediaVariantType variantType;
    private String mimeType;
    private long fileSize;
    private Integer width;
    private Integer height;
    private MediaVariantStatus status;
}
