package com.cheeseocean.im.common.api.media;

import lombok.Data;

import java.io.Serializable;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 创建上传会话返回结果：单次直传含 {@code uploadUrl}，分片上传含 {@code partSize}/{@code totalParts}；
 * 不向客户端暴露 {@code providerUploadId}、{@code bucket} 与 {@code objectKey}。
 *
 * @author xxxcrel
 */
@Data
public class MediaUploadPlanResult implements Serializable {

    private static final long serialVersionUID = 1L;

    private String mediaId;
    private String uploadId;
    private String uploadMode;
    private String uploadUrl;
    private String httpMethod;
    private Map<String, String> headers = new LinkedHashMap<>();
    private long partSize;
    private int totalParts;
    private long expiresAtMs;
}
