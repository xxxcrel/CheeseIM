package com.cheeseocean.im.postman.delivery;

import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageResp;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchPayload;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchResult;
import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.route.OnlineRouteQueryService;
import com.cheeseocean.im.common.api.rpc.ControlNotificationDispatcher;
import com.cheeseocean.im.common.api.rpc.OnlineDispatcher;
import com.cheeseocean.im.common.core.gateway.GatewayPushResult;
import com.cheeseocean.im.common.core.gateway.GatewayPushTransport;
import com.cheeseocean.im.postman.route.DirectRedisOnlineRouteReader;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.Map;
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

    private final DirectRedisOnlineRouteReader directRedisOnlineRouteReader;
    private final GatewayPushTransport gatewayPushTransport;

    @Autowired
    public ControlNotificationDispatcherImpl(
            ObjectProvider<DirectRedisOnlineRouteReader> directRouteReaderProvider,
            ObjectProvider<GatewayPushTransport> gatewayPushTransportProvider) {
        this.directRedisOnlineRouteReader = directRouteReaderProvider.getIfAvailable();
        this.gatewayPushTransport = gatewayPushTransportProvider.getIfAvailable();
    }

    ControlNotificationDispatcherImpl(ObjectProvider<GatewayPushTransport> gatewayPushTransportProvider) {
        this.directRedisOnlineRouteReader = null;
        this.gatewayPushTransport = gatewayPushTransportProvider.getIfAvailable();
    }

    @Override
    public boolean dispatch(ControlNotificationReq request) {
        if (request == null || isBlank(request.getUserId()) || request.getEnvelope() == null
                || isBlank(request.getDeliveryId())) {
            return false;
        }
        List<RouteSnapshot> routes = directRedisOnlineRouteReader != null
                ? directRedisOnlineRouteReader.findByUser(request.getUserId())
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
