package com.cheeseocean.im.apiserver.model.request;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/**
 * 批量获取短期下载授权 HTTP 请求体（上限 50 条）。
 *
 * @author xxxcrel
 */
@Data
public class BatchMediaDownloadRequest {

    @NotEmpty(message = "mediaIds 不能为空")
    @Size(max = 50, message = "单次最多批量请求 50 个媒体下载链接")
    private List<String> mediaIds;

    /** 可选衍生版本类型（如 {@code original}、{@code thumbnail}），未指定默认 {@code original}。 */
    private String variant;
}
