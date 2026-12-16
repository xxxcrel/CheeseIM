package com.cheeseocean.im.common.api.media;

import lombok.Data;

import java.io.Serializable;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 单个分片上传授权结果。
 *
 * @author xxxcrel
 */
@Data
public class MediaUploadPartGrant implements Serializable {

    private static final long serialVersionUID = 1L;

    private int partNumber;
    private String uploadUrl;
    private String httpMethod;
    private Map<String, String> headers = new LinkedHashMap<>();
    private long expiresAtMs;
}
