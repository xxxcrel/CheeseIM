package com.cheeseocean.im.common.api.message;

import com.cheeseocean.im.common.api.dto.message.SendMessageReq;
import com.cheeseocean.im.common.api.dto.message.SendMessageResp;

/**
 * 服务端消息发送受理 RPC 契约。
 *
 * @author xxxcrel
 */
public interface MessageSender {

    SendMessageResp sendMessage(SendMessageReq req);
}
