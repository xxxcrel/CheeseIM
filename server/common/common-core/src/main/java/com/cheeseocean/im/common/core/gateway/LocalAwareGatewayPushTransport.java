package com.cheeseocean.im.common.core.gateway;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.user.KickoffCommand;
import jakarta.annotation.PreDestroy;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * 本地节点感知的网关直连推流装饰器。
 *
 * <p>命中同 JVM 本地 {@link LocalGatewayDeliveryHandler} 时走零回环进程内异步直派；
 * 其余远程节点与踢线命令全部透传至底层 {@link AsyncGatewayPushTransport}。</p>
 *
 * @author xxxcrel
 */
public class LocalAwareGatewayPushTransport implements AsyncGatewayPushTransport {

    private final AsyncGatewayPushTransport delegate;
    private final Supplier<LocalGatewayDeliveryHandler> localHandlerSupplier;
    private volatile LocalGatewayDeliveryHandler resolvedLocalHandler;
    private volatile boolean localHandlerResolved;

    public LocalAwareGatewayPushTransport(
            AsyncGatewayPushTransport delegate,
            Supplier<LocalGatewayDeliveryHandler> localHandlerSupplier) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.localHandlerSupplier = localHandlerSupplier;
    }

    @Override
    public boolean isAvailable() {
        return delegate.isAvailable() || resolveLocalHandler() != null;
    }

    @Override
    public boolean supportsBatchDelivery() {
        return delegate.supportsBatchDelivery();
    }

    @Override
    public long remainingCircuitOpenMillis(String gatewayNode) {
        if (isLocalNode(gatewayNode)) {
            return 0L;
        }
        return delegate.remainingCircuitOpenMillis(gatewayNode);
    }

    @Override
    public GatewayPushResult pushDelivery(String gatewayNode, DispatchMessageReq req) {
        LocalGatewayDeliveryHandler local = matchLocalHandler(gatewayNode);
        if (local != null) {
            return local.dispatchLocalAsync(req).join();
        }
        return delegate.pushDelivery(gatewayNode, req);
    }

    @Override
    public CompletableFuture<GatewayPushResult> pushDeliveryAsync(String gatewayNode, DispatchMessageReq req) {
        LocalGatewayDeliveryHandler local = matchLocalHandler(gatewayNode);
        if (local != null) {
            return local.dispatchLocalAsync(req);
        }
        return delegate.pushDeliveryAsync(gatewayNode, req);
    }

    @Override
    public CompletableFuture<List<GatewayPushResult>> pushDeliveryBatchAsync(
            String gatewayNode,
            List<DispatchMessageReq> requests) {
        if (requests == null || requests.isEmpty()) {
            return CompletableFuture.completedFuture(List.of());
        }
        LocalGatewayDeliveryHandler local = matchLocalHandler(gatewayNode);
        if (local != null) {
            List<CompletableFuture<GatewayPushResult>> futures = new ArrayList<>(requests.size());
            for (DispatchMessageReq req : requests) {
                futures.add(local.dispatchLocalAsync(req)
                        .exceptionally(ex -> GatewayPushResult.fallback(
                                GatewayPushFailureReason.TRANSPORT_ERROR,
                                ex.getClass().getSimpleName())));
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
        return delegate.pushDeliveryBatchAsync(gatewayNode, requests);
    }

    @Override
    public CompletableFuture<GatewayPushResult> pushKickoffAsync(String gatewayNode, KickoffCommand command) {
        return delegate.pushKickoffAsync(gatewayNode, command);
    }

    @Override
    public GatewayPushResult pushKickoff(String gatewayNode, KickoffCommand command) {
        return delegate.pushKickoff(gatewayNode, command);
    }

    @PreDestroy
    public void shutdown() {
        if (delegate instanceof NettyGatewayPushTransport nettyTransport) {
            nettyTransport.shutdown();
        }
    }

    private boolean isLocalNode(String gatewayNode) {
        return matchLocalHandler(gatewayNode) != null;
    }

    private LocalGatewayDeliveryHandler matchLocalHandler(String gatewayNode) {
        if (gatewayNode == null || gatewayNode.isBlank()) {
            return null;
        }
        LocalGatewayDeliveryHandler handler = resolveLocalHandler();
        if (handler == null) {
            return null;
        }
        String localId = handler.localNodeId();
        return localId != null && localId.equals(gatewayNode) ? handler : null;
    }

    private LocalGatewayDeliveryHandler resolveLocalHandler() {
        if (!localHandlerResolved) {
            LocalGatewayDeliveryHandler handler =
                    localHandlerSupplier == null ? null : localHandlerSupplier.get();
            this.resolvedLocalHandler = handler;
            this.localHandlerResolved = true;
        }
        return resolvedLocalHandler;
    }
}
