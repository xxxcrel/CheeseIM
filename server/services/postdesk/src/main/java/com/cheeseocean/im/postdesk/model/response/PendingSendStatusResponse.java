package com.cheeseocean.im.postdesk.model.response;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 会话内待确认发送消息终态批量查询响应。
 *
 * @author xxxcrel
 */
@Data
public class PendingSendStatusResponse {

    private String conversationId;
    private List<PendingSendStatusItemResponse> items = new ArrayList<>();
}
