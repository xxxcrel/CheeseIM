package com.cheeseocean.im.common.api.media;

import lombok.Data;

import java.io.Serializable;

/**
 * 创建媒体上传会话的 RPC 入参，仅承载业务所需字段，禁止客户端指定 Bucket、ObjectKey 或底层 Provider。
 *
 * @author xxxcrel
 */
@Data
public class MediaCreateUploadCommand implements Serializable {

    private static final long serialVersionUID = 1L;

    private String tenantId;
    private String ownerId;
    private MediaType mediaType;
    private String fileName;
    private String mimeType;
    private long fileSize;
    private String checksum;
    private Integer width;
    private Integer height;
    private Integer durationMs;
}
