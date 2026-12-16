package com.cheeseocean.im.apiserver.model.response;

import lombok.Data;

import java.util.Map;

/**
 * 短期下载授权 HTTP 响应（单条与批量接口共用）。
 *
 * @author xxxcrel
 */
@Data
public class MediaDownloadGrantResponse {

    private String mediaId;
    private boolean allowed;
    private Integer errorCode;
    private String errorMessage;
    private String downloadUrl;
    private Map<String, String> headers;
    private long expiresAtMs;
}
