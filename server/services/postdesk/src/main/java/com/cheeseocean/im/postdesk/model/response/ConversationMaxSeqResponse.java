package com.cheeseocean.im.postdesk.model.response;

import lombok.Data;

/**
 * 会话最大序列号响应。
 *
 * @author xxxcrel
 */
@Data
public class ConversationMaxSeqResponse {

    private String conversationId;
    private long maxSeq;
}
