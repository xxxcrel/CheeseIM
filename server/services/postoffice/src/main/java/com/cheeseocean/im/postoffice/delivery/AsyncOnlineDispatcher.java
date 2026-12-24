package com.cheeseocean.im.postoffice.delivery;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageResp;
import com.cheeseocean.im.common.api.dispatch.OnlineDispatcher;

import java.util.concurrent.CompletableFuture;

/**
 * 网关本地异步在线投递扩展接口，供 {@code GatewayPushServerHandler} 非阻塞等待下行写入与去重提交。
 *
 * @author xxxcrel
 */
public interface AsyncOnlineDispatcher extends OnlineDispatcher {

    /**
     * 异步发起本地连接写入并在写回执完成后返回投递结果，不阻塞调用方分片线程。
     */
    CompletableFuture<DispatchMessageResp> dispatchMessageAsync(DispatchMessageReq req);
}
