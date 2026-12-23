package com.cheeseocean.im.common.api.media;

import com.cheeseocean.im.common.api.enums.ErrorCode;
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
    /** 拒绝时返回稳定非零 {@link ErrorCode} 数字码；允许下载时为 null。 */
    private Integer errorCode;
    private String downloadUrl;
    private Map<String, String> headers = new LinkedHashMap<>();
    private long expiresAtMs;

    /**
     * 创建允许下载的授权结果。
     */
    public static MediaDownloadGrantResult allowed(
            String mediaId,
            String downloadUrl,
            Map<String, String> headers,
            long expiresAtMs) {
        MediaDownloadGrantResult item = new MediaDownloadGrantResult();
        item.setMediaId(mediaId);
        item.setAllowed(true);
        item.setErrorCode(null);
        item.setDownloadUrl(downloadUrl);
        item.setHeaders(headers == null ? new LinkedHashMap<>() : new LinkedHashMap<>(headers));
        item.setExpiresAtMs(expiresAtMs);
        return item;
    }

    /**
     * 创建拒绝下载的授权结果，仅接受非零 {@link ErrorCode} 且不签发任何下载地址。
     */
    public static MediaDownloadGrantResult rejected(String mediaId, ErrorCode errorCode) {
        if (errorCode == null || errorCode.getCode() == 0) {
            throw new IllegalArgumentException("MediaDownloadGrantResult rejection requires a non-zero ErrorCode");
        }
        MediaDownloadGrantResult item = new MediaDownloadGrantResult();
        item.setMediaId(mediaId);
        item.setAllowed(false);
        item.setErrorCode(errorCode.getCode());
        item.setDownloadUrl(null);
        item.setHeaders(new LinkedHashMap<>());
        item.setExpiresAtMs(0L);
        return item;
    }
}
