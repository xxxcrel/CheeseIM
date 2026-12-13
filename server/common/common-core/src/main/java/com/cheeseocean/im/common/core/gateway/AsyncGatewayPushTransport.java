package com.cheeseocean.im.common.core.gateway;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.user.KickoffCommand;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * 异步网关直连推流扩展端口。
 *
 * <p>由支持单连接多路复用并发派发的客户端实现（如 {@link NettyGatewayPushTransport}），
 * 供批量投递消费者一次性发出整批推流请求再统一收敛结果。</p>
 *
 * @author xxxcrel
 */
public interface AsyncGatewayPushTransport extends GatewayPushTransport {

    /**
     * 异步向指定网关节点直推在线消息，返回始终以确定 {@link GatewayPushResult} 完成的 Future。
     */
    CompletableFuture<GatewayPushResult> pushDeliveryAsync(String gatewayNode, DispatchMessageReq req);

    /**
     * 异步向指定网关节点下发跨节点踢线指令，返回始终以确定 {@link GatewayPushResult} 完成的 Future。
     */
    default CompletableFuture<GatewayPushResult> pushKickoffAsync(String gatewayNode, KickoffCommand command) {
        return CompletableFuture.completedFuture(pushKickoff(gatewayNode, command));
    }

    /**
     * 声明实现是否原生支持多条在线投递合帧发送（{@code DELIVERY_BATCH_REQ}）。
     */
    default boolean supportsBatchDelivery() {
        return false;
    }

    /**
     * 返回指定网关节点当前熔断剩余开启时长（毫秒）；未熔断或不支持熔断时返回 0。
     */
    default long remainingCircuitOpenMillis(String gatewayNode) {
        return 0L;
    }

    /**
     * 异步向指定网关节点批量合帧直推多条在线消息，返回列表与入参 {@code requests} 一一对应。
     */
    default CompletableFuture<List<GatewayPushResult>> pushDeliveryBatchAsync(
            String gatewayNode,
            List<DispatchMessageReq> requests) {
        if (requests == null || requests.isEmpty()) {
            return CompletableFuture.completedFuture(List.of());
        }
        List<CompletableFuture<GatewayPushResult>> futures = new ArrayList<>(requests.size());
        for (DispatchMessageReq req : requests) {
            futures.add(pushDeliveryAsync(gatewayNode, req));
        }
        return CompletableFuture.allOf(futures.toArray(new CompletableFuture<?>[0]))
                .thenApply(ignored -> {
                    List<GatewayPushResult> results = new ArrayList<>(futures.size());
                    for (CompletableFuture<GatewayPushResult> future : futures) {
                        results.add(future.join());
                    }
                    return results;
                });
    }
}
