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

    /**
     * 投递单条控制通知；统一走批量路由查询与异步推流主路径，命中 2s L0 正向路由缓存并支持失活自愈。
     */
    @Override
    public boolean dispatch(ControlNotificationReq request) {
        if (!isValidRequest(request)) {
            return false;
        }
        List<Boolean> results = dispatchBatchWithPreloadedRoutes(List.of(request), null);
        return !results.isEmpty() && Boolean.TRUE.equals(results.get(0));
    }

    /**
     * 批量投递控制通知；合并路由查询并按网关节点合帧异步直推。
     */
    @Override
    public List<Boolean> dispatchBatch(List<ControlNotificationReq> requests) {
        return dispatchBatchWithPreloadedRoutes(requests, null);
    }

    /**
     * 复用上游调度器已批量查出的在线路由，避免在控制事件补偿链路中重复触发 {@code findByUsers} Redis 扇出；
     * 当使用本地路由服务直查且缓存路由直推失败时，仅对失败用户驱逐本地缓存并绕过缓存重查一次。
     */
    public List<Boolean> dispatchBatchWithPreloadedRoutes(
            List<ControlNotificationReq> requests,
            Map<String, List<RouteSnapshot>> preloadedRoutes) {
        if (requests == null || requests.isEmpty()) {
            return List.of();
        }
        Set<String> userIds = new LinkedHashSet<>(requests.size());
        for (ControlNotificationReq req : requests) {
            if (isValidRequest(req)) {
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
                List<RouteSnapshot> routes = onlineRouteQueryService == null
                        ? List.of()
                        : onlineRouteQueryService.findByUser(userId);
                routesByUser.put(userId, routes == null ? List.of() : routes);
            }
        }

        boolean[] accepted = new boolean[requests.size()];
        List<Integer> dispatchedIndices = new ArrayList<>(requests.size());
        for (int i = 0; i < requests.size(); i++) {
            ControlNotificationReq request = requests.get(i);
            if (!isValidRequest(request)) {
                continue;
            }
            List<RouteSnapshot> routes = routesByUser.get(request.getUserId());
            if (routes != null && !routes.isEmpty()) {
                dispatchedIndices.add(i);
            }
        }
        if (dispatchedIndices.isEmpty()) {
            return Collections.nCopies(requests.size(), Boolean.FALSE);
        }

        dispatchToRoutes(requests, routesByUser, dispatchedIndices, accepted);

        // 仅当由本服务通过 OnlineRouteService 查路由且非空路由仍全部投递失败时，执行一次陈旧路由驱逐与直查自愈。
        if (onlineRouteService != null && preloadedRoutes == null) {
            List<Integer> staleIndices = null;
            for (int index : dispatchedIndices) {
                if (!accepted[index]) {
                    if (staleIndices == null) {
                        staleIndices = new ArrayList<>();
                    }
                    staleIndices.add(index);
                }
            }
            if (staleIndices != null) {
                Set<String> staleUserIds = new LinkedHashSet<>(staleIndices.size());
                for (int index : staleIndices) {
                    staleUserIds.add(requests.get(index).getUserId());
                }
                onlineRouteService.invalidateLocalRoutes(staleUserIds);
                Map<String, List<RouteSnapshot>> freshRoutesByUser =
                        onlineRouteService.findByUsersFresh(staleUserIds);
                if (freshRoutesByUser != null && !freshRoutesByUser.isEmpty()) {
                    List<Integer> retryIndices = new ArrayList<>(staleIndices.size());
                    for (int index : staleIndices) {
                        List<RouteSnapshot> freshRoutes = freshRoutesByUser.get(requests.get(index).getUserId());
                        if (freshRoutes != null && !freshRoutes.isEmpty()) {
                            retryIndices.add(index);
                        }
                    }
                    if (!retryIndices.isEmpty()) {
                        dispatchToRoutes(requests, freshRoutesByUser, retryIndices, accepted);
                    }
                }
            }
        }

        List<Boolean> resultList = new ArrayList<>(requests.size());
        for (boolean ok : accepted) {
            resultList.add(ok);
        }
        return resultList;
    }

    /**
     * 将指定下标的控制通知按目标用户的网关节点分组，优先经异步推流通道派发并等待收敛结果。
     */
    private void dispatchToRoutes(
            List<ControlNotificationReq> requests,
            Map<String, List<RouteSnapshot>> routesByUser,
            List<Integer> targetIndices,
            boolean[] accepted) {
        boolean asyncCapable = gatewayPushTransport instanceof AsyncGatewayPushTransport
                && gatewayPushTransport.isAvailable();
        boolean batchCapable = asyncCapable
                && ((AsyncGatewayPushTransport) gatewayPushTransport).supportsBatchDelivery();

        List<PendingDispatch> pendingAsync = new ArrayList<>();
        Map<String, List<PendingBatchItem>> batchedByNode = new LinkedHashMap<>();

        for (int index : targetIndices) {
            ControlNotificationReq request = requests.get(index);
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
                                .add(new PendingBatchItem(index, dispatchRequest));
                    } else if (asyncCapable) {
                        AsyncGatewayPushTransport asyncTransport = (AsyncGatewayPushTransport) gatewayPushTransport;
                        pendingAsync.add(new PendingDispatch(
                                index, asyncTransport.pushDeliveryAsync(gatewayNode, dispatchRequest)));
                    } else {
                        GatewayPushResult pushResult = gatewayPushTransport.pushDelivery(gatewayNode, dispatchRequest);
                        if (pushResult != null && pushResult.isDelivered()) {
                            accepted[index] = true;
                        }
                    }
                    continue;
                }
                if (onlineDispatcher != null
                        && hasSuccessfulDispatch(onlineDispatcher.dispatchMessage(dispatchRequest))) {
                    accepted[index] = true;
                }
            }
        }

        if (!batchedByNode.isEmpty()) {
            AsyncGatewayPushTransport asyncTransport = (AsyncGatewayPushTransport) gatewayPushTransport;
            List<PendingBatchNode> nodeFutures = new ArrayList<>(batchedByNode.size());
            for (Map.Entry<String, List<PendingBatchItem>> entry : batchedByNode.entrySet()) {
                List<PendingBatchItem> items = entry.getValue();
                List<DispatchMessageReq> nodeReqs = items.stream().map(PendingBatchItem::req).toList();
                CompletableFuture<List<GatewayPushResult>> future =
                        asyncTransport.pushDeliveryBatchAsync(entry.getKey(), nodeReqs);
                if (future != null) {
                    nodeFutures.add(new PendingBatchNode(items, future));
                }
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
            if (pending.future() == null) {
                continue;
            }
            try {
                GatewayPushResult result = pending.future().join();
                if (result != null && result.isDelivered()) {
                    accepted[pending.requestIndex()] = true;
                }
            } catch (RuntimeException ignored) {
                // 单条直推失败由 outbox 补偿调度器收口。
            }
        }
    }

    private boolean isValidRequest(ControlNotificationReq request) {
        return request != null
                && !isBlank(request.getUserId())
                && request.getEnvelope() != null
                && !isBlank(request.getDeliveryId());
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
