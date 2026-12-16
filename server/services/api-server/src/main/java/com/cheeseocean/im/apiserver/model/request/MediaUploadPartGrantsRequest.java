package com.cheeseocean.im.apiserver.model.request;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/**
 * 申请分片上传授权 HTTP 请求体。
 *
 * @author xxxcrel
 */
@Data
public class MediaUploadPartGrantsRequest {

    @NotEmpty(message = "partNumbers 不能为空")
    @Size(max = 20, message = "单次最多申请 20 个分片授权")
    private List<Integer> partNumbers;
}
