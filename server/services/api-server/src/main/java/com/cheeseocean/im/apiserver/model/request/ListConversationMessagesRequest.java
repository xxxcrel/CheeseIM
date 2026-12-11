package com.cheeseocean.im.apiserver.model.request;

import lombok.Data;

/**
 * 按会话拉取历史消息请求参数。
 *
 * @author xxxcrel
 */
@Data
public class ListConversationMessagesRequest {
    private String conversationId;
    private int limit = 50;
}
