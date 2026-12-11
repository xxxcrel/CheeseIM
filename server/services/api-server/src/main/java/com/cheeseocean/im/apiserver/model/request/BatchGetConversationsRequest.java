package com.cheeseocean.im.apiserver.model.request;

import lombok.Data;

import java.util.List;

/**
 * 批量查询会话请求参数。
 *
 * @author xxxcrel
 */
@Data
public class BatchGetConversationsRequest {
    private List<String> conversationIds;
}
