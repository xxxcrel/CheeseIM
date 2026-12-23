package com.cheeseocean.im.common.api.dispatch;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageResp;

/**
 * 在线消息投递 RPC 契约（网关直推不可用时的降级通道）。
 *
 * @author xxxcrel
 */
public interface OnlineDispatcher {

    DispatchMessageResp dispatchMessage(DispatchMessageReq req);
}
