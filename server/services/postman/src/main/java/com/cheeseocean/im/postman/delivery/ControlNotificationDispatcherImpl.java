package com.cheeseocean.im.postman.delivery;

import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageResp;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchPayload;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchResult;
import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.route.OnlineRouteQueryService;
import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import com.cheeseocean.im.common.api.dispatch.OnlineDispatcher;
import com.cheeseocean.im.common.core.gateway.AsyncGatewayPushTransport;
import com.cheeseocean.im.common.core.gateway.GatewayPushResult;
import com.cheeseocean.im.common.core.gateway.GatewayPushTransport;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

/**
 * 控制通知跨节点投递实现。
 *
 * <p>复用网关直连推流通道，仅影响指定用户的当前在线端，不触发离线推送。</p>
 *
 * @author xxxcrel
 */
@DubboService(retries = 0)
public class ControlNotificationDispatcherImpl implements ControlNotificationDispatcher {

    @DubboReference(check = false)
    private OnlineRouteQueryService onlineRouteQueryService;

    @DubboReference(check = false, retries = 0)
    private OnlineDispatcher onlineDispatcher;

    private final OnlineRouteService onlineRouteService;
    private final GatewayPushTransport gatewayPushTransport;

    @Autowired
    public ControlNotificationDispatcherImpl(
            ObjectProvider<OnlineRouteService> onlineRouteServiceProvider,
            ObjectProvider<GatewayPushTransport> gatewayPushTransportProvider) {
        this.onlineRouteService = onlineRouteServiceProvider == null ? null : onlineRouteServiceProvider.getIfAvailable();
        this.gatewayPushTransport = gatewayPushTransportProvider.getIfAvailable();
    }

    ControlNotificationDispatcherImpl(ObjectProvider<GatewayPushTransport> gatewayPushTransportProvider) {
        this.onlineRouteService = null;
        this.gatewayPushTransport = gatewayPushTransportProvider.getIfAvailable();
    }

    @Override
    public boolean dispatch(ControlNotificationReq request) {
        if (request == null || isBlank(request.getUserId()) || request.getEnvelope() == null
                || isBlank(request.getDeliveryId())) {
            return false;
        }
        List<RouteSnapshot> routes = onlineRouteService != null
                ? onlineRouteService.findByUser(request.getUserId())
                : onlineRouteQueryService.findByUser(request.getUserId());
        if (routes == null || routes.isEmpty()) {
            return false;
        }
        Map<String, List<RouteSnapshot>> routesByNode = routes.stream()
                .filter(route -> route != null)
                .collect(Collectors.groupingBy(route -> hasNode(route) ? route.getGatewayNode() : ""));
        boolean accepted = false;
        for (Map.Entry<String, List<RouteSnapshot>> entry : routesByNode.entrySet()) {
            DispatchMessageReq dispatchRequest = buildDispatchRequest(request, entry.getValue());
            if (!entry.getKey().isEmpty() && gatewayPushTransport != null && gatewayPushTransport.isAvailable()) {
                GatewayPushResult pushResult = gatewayPushTransport.pushDelivery(entry.getKey(), dispatchRequest);
                if (pushResult != null && pushResult.isDelivered()) {
                    accepted = true;
                }
                continue;
            }
            accepted |= hasSuccessfulDispatch(onlineDispatcher.dispatchMessage(dispatchRequest));
        }
        return accepted;
    }

    @Override
    public List<Boolean> dispatchBatch(List<ControlNotificationReq> requests) {
        return dispatchBatchWithPreloadedRoutes(requests, null);
    }

    /**
     * 复用上游调度器已批量查出的在线路由，避免在控制事件补偿链路中重复触发 {@code findByUsers} Redis 扇出。
     */
    public List<Boolean> dispatchBatchWithPreloadedRoutes(
            List<ControlNotificationReq> requests,
            Map<String, List<RouteSnapshot>> preloadedRoutes) {
        if (requests == null || requests.isEmpty()) {
            return List.of();
        }
        if (requests.size() == 1 && preloadedRoutes == null) {
            return List.of(dispatch(requests.get(0)));
        }
        Set<String> userIds = new LinkedHashSet<>(requests.size());
        for (ControlNotificationReq req : requests) {
            if (req != null && !isBlank(req.getUserId()) && req.getEnvelope() != null && !isBlank(req.getDeliveryId())) {
                userIds.add(req.getUserId());
            }
        }
        if (userIds.isEmpty()) {
            return Collections.nCopies(requests.size(), Boolean.FALSE);
        }
        Map<String, List<RouteSnapshot>> routesByUser;
        if (preloadedRoutes != null) {
            routesByUser = preloadedRoutes;
        } else if (onlineRouteService != null) {
            Map<String, List<RouteSnapshot>> fetched = onlineRouteService.findByUsers(userIds);
            routesByUser = fetched == null ? Map.of() : fetched;
        } else {
            routesByUser = new LinkedHashMap<>(userIds.size());
            for (String userId : userIds) {
                List<RouteSnapshot> routes = onlineRouteQueryService.findByUser(userId);
                routesByUser.put(userId, routes == null ? List.of() : routes);
            }
        }

        boolean asyncCapable = gatewayPushTransport instanceof AsyncGatewayPushTransport
                && gatewayPushTransport.isAvailable();
        boolean batchCapable = asyncCapable
                && ((AsyncGatewayPushTransport) gatewayPushTransport).supportsBatchDelivery();

        boolean[] accepted = new boolean[requests.size()];
        List<PendingDispatch> pendingAsync = new ArrayList<>();
        Map<String, List<PendingBatchItem>> batchedByNode = new LinkedHashMap<>();

        for (int i = 0; i < requests.size(); i++) {
            ControlNotificationReq request = requests.get(i);
            if (request == null || isBlank(request.getUserId()) || request.getEnvelope() == null
                    || isBlank(request.getDeliveryId())) {
                continue;
            }
            List<RouteSnapshot> routes = routesByUser.getOrDefault(request.getUserId(), List.of());
            if (routes == null || routes.isEmpty()) {
                continue;
            }
            Map<String, List<RouteSnapshot>> routesByNode = routes.stream()
                    .filter(route -> route != null)
                    .collect(Collectors.groupingBy(route -> hasNode(route) ? route.getGatewayNode() : ""));
            for (Map.Entry<String, List<RouteSnapshot>> entry : routesByNode.entrySet()) {
                DispatchMessageReq dispatchRequest = buildDispatchRequest(request, entry.getValue());
                String gatewayNode = entry.getKey();
                if (!gatewayNode.isEmpty() && gatewayPushTransport != null && gatewayPushTransport.isAvailable()) {
                    if (batchCapable) {
                        batchedByNode.computeIfAbsent(gatewayNode, ignored -> new ArrayList<>())
                                .add(new PendingBatchItem(i, dispatchRequest));
                    } else if (asyncCapable) {
                        AsyncGatewayPushTransport asyncTransport = (AsyncGatewayPushTransport) gatewayPushTransport;
                        pendingAsync.add(new PendingDispatch(
                                i, asyncTransport.pushDeliveryAsync(gatewayNode, dispatchRequest)));
                    } else {
                        GatewayPushResult pushResult = gatewayPushTransport.pushDelivery(gatewayNode, dispatchRequest);
                        if (pushResult != null && pushResult.isDelivered()) {
                            accepted[i] = true;
                        }
                    }
                    continue;
                }
                if (hasSuccessfulDispatch(onlineDispatcher.dispatchMessage(dispatchRequest))) {
                    accepted[i] = true;
                }
            }
        }

        if (!batchedByNode.isEmpty()) {
            AsyncGatewayPushTransport asyncTransport = (AsyncGatewayPushTransport) gatewayPushTransport;
            List<PendingBatchNode> nodeFutures = new ArrayList<>(batchedByNode.size());
            for (Map.Entry<String, List<PendingBatchItem>> entry : batchedByNode.entrySet()) {
                List<PendingBatchItem> items = entry.getValue();
                List<DispatchMessageReq> nodeReqs = items.stream().map(PendingBatchItem::req).toList();
                nodeFutures.add(new PendingBatchNode(
                        items, asyncTransport.pushDeliveryBatchAsync(entry.getKey(), nodeReqs)));
            }
            for (PendingBatchNode nodeFuture : nodeFutures) {
                try {
                    List<GatewayPushResult> nodeResults = nodeFuture.future().join();
                    if (nodeResults != null) {
                        for (int k = 0; k < Math.min(nodeResults.size(), nodeFuture.items().size()); k++) {
                            GatewayPushResult result = nodeResults.get(k);
                            if (result != null && result.isDelivered()) {
                                accepted[nodeFuture.items().get(k).requestIndex()] = true;
                            }
                        }
                    }
                } catch (RuntimeException ignored) {
                    // 单节点直推失败由 outbox 补偿调度器收口。
                }
            }
        }

        for (PendingDispatch pending : pendingAsync) {
            try {
                GatewayPushResult result = pending.future().join();
                if (result != null && result.isDelivered()) {
                    accepted[pending.requestIndex()] = true;
                }
            } catch (RuntimeException ignored) {
                // 单条直推失败由 outbox 补偿调度器收口。
            }
        }

        List<Boolean> resultList = new ArrayList<>(requests.size());
        for (boolean ok : accepted) {
            resultList.add(ok);
        }
        return resultList;
    }

    private record PendingDispatch(int requestIndex, CompletableFuture<GatewayPushResult> future) {
    }

    private record PendingBatchItem(int requestIndex, DispatchMessageReq req) {
    }

    private record PendingBatchNode(
            List<PendingBatchItem> items,
            CompletableFuture<List<GatewayPushResult>> future) {
    }

    private DispatchMessageReq buildDispatchRequest(
            ControlNotificationReq request,
            List<RouteSnapshot> routes) {
        DispatchPayload payload = new DispatchPayload();
        payload.setEnvelope(request.getEnvelope());
        payload.setDeliveryId(request.getDeliveryId());
        DispatchMessageReq dispatchRequest = new DispatchMessageReq();
        dispatchRequest.setUserId(request.getUserId());
        dispatchRequest.setPayload(payload);
        dispatchRequest.setConnectionIds(routes.stream()
                .map(RouteSnapshot::getConnectionId)
                .filter(connectionId -> !isBlank(connectionId))
                .toList());
        return dispatchRequest;
    }

    private boolean hasSuccessfulDispatch(DispatchMessageResp response) {
        if (response == null || response.getResults() == null) {
            return false;
        }
        return response.getResults().stream().anyMatch(DispatchResult::isSuccess);
    }

    private boolean hasNode(RouteSnapshot route) {
        return !isBlank(route.getGatewayNode());
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
