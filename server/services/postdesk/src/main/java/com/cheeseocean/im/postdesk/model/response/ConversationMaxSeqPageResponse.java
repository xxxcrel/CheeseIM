package com.cheeseocean.im.postdesk.model.response;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 分页查询会话最大序列号 HTTP 响应。
 *
 * @author xxxcrel
 */
@Data
public class ConversationMaxSeqPageResponse {

    private List<ConversationMaxSeqResponse> items = new ArrayList<>();
    private String nextCursor;
    private boolean hasMore;
}
