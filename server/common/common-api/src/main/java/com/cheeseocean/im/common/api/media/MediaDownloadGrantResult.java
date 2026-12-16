package com.cheeseocean.im.common.api.media;

import lombok.Data;

import java.io.Serializable;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 单条短期下载授权结果，支持批量下载时按项反馈成功或拒绝原因。
 *
 * @author xxxcrel
 */
@Data
public class MediaDownloadGrantResult implements Serializable {

    private static final long serialVersionUID = 1L;

    private String mediaId;
    private boolean allowed;
    private Integer errorCode;
    private String errorMessage;
    private String downloadUrl;
    private Map<String, String> headers = new LinkedHashMap<>();
    private long expiresAtMs;
}
