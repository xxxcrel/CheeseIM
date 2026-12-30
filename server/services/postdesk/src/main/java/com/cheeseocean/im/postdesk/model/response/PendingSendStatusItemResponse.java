package com.cheeseocean.im.postdesk.model.response;

import lombok.Data;

/**
 * 单条待确认发送消息的终态响应。
 *
 * @author xxxcrel
 */
@Data
public class PendingSendStatusItemResponse {

    private String clientMsgId;
    private String status;
    private String serverMsgId;
    private long seq;
    private int errorCode;
    private long rejectedAt;
}
