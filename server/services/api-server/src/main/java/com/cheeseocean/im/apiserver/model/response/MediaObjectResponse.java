package com.cheeseocean.im.apiserver.model.response;

import lombok.Data;

import java.util.List;

/**
 * 媒体对象基础信息 HTTP 响应。
 *
 * @author xxxcrel
 */
@Data
public class MediaObjectResponse {

    private String mediaId;
    private String ownerId;
    private String mediaType;
    private String fileName;
    private String mimeType;
    private long fileSize;
    private String checksum;
    private Integer width;
    private Integer height;
    private Integer durationMs;
    private String status;
    private long createdAt;
    private long updatedAt;
    private List<MediaVariantResponse> variants;
}
