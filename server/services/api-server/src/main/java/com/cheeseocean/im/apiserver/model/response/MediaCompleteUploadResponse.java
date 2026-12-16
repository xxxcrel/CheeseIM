package com.cheeseocean.im.apiserver.model.response;

import lombok.Data;

/**
 * 完成上传 HTTP 响应，包含校验后的媒体元信息与短期 {@code attachmentToken}。
 *
 * @author xxxcrel
 */
@Data
public class MediaCompleteUploadResponse {

    private MediaObjectResponse media;
    private String attachmentToken;
    private long attachmentTokenExpiresAtMs;
}
