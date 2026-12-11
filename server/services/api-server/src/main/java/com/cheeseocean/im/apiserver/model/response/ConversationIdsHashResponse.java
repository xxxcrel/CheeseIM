package com.cheeseocean.im.apiserver.model.response;

import lombok.Data;

/**
 * 会话 ID 集合摘要响应体。
 *
 * @author xxxcrel
 */
@Data
public class ConversationIdsHashResponse {
    private long hash;
}
