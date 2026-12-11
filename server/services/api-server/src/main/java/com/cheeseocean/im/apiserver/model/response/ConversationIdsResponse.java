package com.cheeseocean.im.apiserver.model.response;

import lombok.Data;

import java.util.List;

/**
 * 会话 ID 列表响应体。
 *
 * @author xxxcrel
 */
@Data
public class ConversationIdsResponse {
    private List<String> conversationIds;
}
