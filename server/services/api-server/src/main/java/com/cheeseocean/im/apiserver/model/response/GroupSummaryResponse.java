package com.cheeseocean.im.apiserver.model.response;

import lombok.Data;

/**
 * 群聊摘要响应模型。
 *
 * @author xxxcrel
 */
@Data
public class GroupSummaryResponse {

    private String groupId;
    private String groupName;
    private String avatarUrl;
}
