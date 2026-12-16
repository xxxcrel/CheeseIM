package com.cheeseocean.im.common.api.media;

import lombok.Data;

import java.io.Serializable;

/**
 * 完成上传返回结果：包含校验后的媒体元信息，以及供 {@code postoffice} 本地零 RPC 验签的短期 {@code attachmentToken}。
 *
 * @author xxxcrel
 */
@Data
public class MediaCompleteUploadResult implements Serializable {

    private static final long serialVersionUID = 1L;

    private MediaObjectInfo media;
    private String attachmentToken;
    private long attachmentTokenExpiresAtMs;
}
