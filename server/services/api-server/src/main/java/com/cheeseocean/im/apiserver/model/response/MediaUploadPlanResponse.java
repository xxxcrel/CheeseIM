package com.cheeseocean.im.apiserver.model.response;

import lombok.Data;

import java.util.Map;

/**
 * 创建上传会话 HTTP 响应。
 *
 * @author xxxcrel
 */
@Data
public class MediaUploadPlanResponse {

    private String mediaId;
    private String uploadId;
    private String uploadMode;
    private String uploadUrl;
    private String httpMethod;
    private Map<String, String> headers;
    private long partSize;
    private int totalParts;
    private long expiresAtMs;
}
