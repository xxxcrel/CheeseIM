package com.cheeseocean.im.apiserver.model.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import lombok.Data;

/**
 * 创建媒体上传会话 HTTP 请求体。
 *
 * @author xxxcrel
 */
@Data
public class CreateMediaUploadRequest {

    @NotBlank(message = "mediaType 不能为空")
    private String mediaType;

    private String fileName;

    private String mimeType;

    @Positive(message = "fileSize 必须大于 0")
    private long fileSize;

    private String checksum;

    private Integer width;

    private Integer height;

    private Integer durationMs;
}
