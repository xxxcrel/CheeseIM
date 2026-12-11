package com.cheeseocean.im.apiserver.model.request;

import lombok.Data;

/**
 * 查询单个会话请求参数。
 *
 * @author xxxcrel
 */
@Data
public class GetConversationRequest {
    private String conversationId;
}
