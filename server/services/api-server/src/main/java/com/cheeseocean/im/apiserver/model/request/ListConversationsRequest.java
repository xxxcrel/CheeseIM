package com.cheeseocean.im.apiserver.model.request;

import lombok.Data;

/**
 * 查询会话列表请求参数。
 *
 * @author xxxcrel
 */
@Data
public class ListConversationsRequest {
    private int limit = 20;
}
