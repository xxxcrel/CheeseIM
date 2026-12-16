package com.cheeseocean.im.apiserver.model.request;

import lombok.Data;

import java.util.List;

/**
 * 完成媒体上传 HTTP 请求体（单次 PUT 时 {@code parts} 可省略，Multipart 时必填）。
 *
 * @author xxxcrel
 */
@Data
public class CompleteMediaUploadRequest {

    private List<CompletedPartItem> parts;

    @Data
    public static class CompletedPartItem {
        private int partNumber;
        private String etag;
    }
}
