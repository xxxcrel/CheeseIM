package com.cheeseocean.im.apiserver.model.response;

import lombok.Data;

/**
 * 媒体衍生版本（缩略图/视频封面）HTTP 响应模型。
 *
 * @author xxxcrel
 */
@Data
public class MediaVariantResponse {

    private String variantId;
    private String variantType;
    private String mimeType;
    private long fileSize;
    private Integer width;
    private Integer height;
    private String status;
}
