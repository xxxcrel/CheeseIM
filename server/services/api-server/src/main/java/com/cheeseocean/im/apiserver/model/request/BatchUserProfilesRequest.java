package com.cheeseocean.im.apiserver.model.request;

import lombok.Data;

import java.util.List;

/**
 * 批量查询用户公开基础资料请求体。
 *
 * @author xxxcrel
 */
@Data
public class BatchUserProfilesRequest {
    private List<String> userIds;
}
