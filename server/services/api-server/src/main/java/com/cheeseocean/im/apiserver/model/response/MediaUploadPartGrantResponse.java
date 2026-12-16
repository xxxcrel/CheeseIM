package com.cheeseocean.im.apiserver.model.response;

import lombok.Data;

import java.util.Map;

/**
 * 单个分片上传授权 HTTP 响应。
 *
 * @author xxxcrel
 */
@Data
public class MediaUploadPartGrantResponse {

    private int partNumber;
    private String uploadUrl;
    private String httpMethod;
    private Map<String, String> headers;
    private long expiresAtMs;
}
