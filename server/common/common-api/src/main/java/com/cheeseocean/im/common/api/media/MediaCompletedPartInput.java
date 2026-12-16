package com.cheeseocean.im.common.api.media;

import lombok.Data;

import java.io.Serializable;

/**
 * 客户端提交的已上传分片摘要。
 *
 * @author xxxcrel
 */
@Data
public class MediaCompletedPartInput implements Serializable {

    private static final long serialVersionUID = 1L;

    private int partNumber;
    private String etag;
}
