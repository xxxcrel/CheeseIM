package com.cheeseocean.im.postman.ops;

import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.core.ops.OpsDiagnosticsProvider;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code postman} 只读在线路由快照诊断提供者。
 *
 * @author xxxcrel
 */
@Component
public class PostManDiagnosticsProvider implements OpsDiagnosticsProvider {

    private final OnlineRouteService onlineRouteService;

    public PostManDiagnosticsProvider(ObjectProvider<OnlineRouteService> onlineRouteServiceProvider) {
        this.onlineRouteService = onlineRouteServiceProvider.getIfAvailable();
    }

    @Override
    public Map<String, Object> diagnoseUser(String userId) {
        if (onlineRouteService == null) {
            return Map.of();
        }
        List<RouteSnapshot> routes = onlineRouteService.findByUser(userId);
        List<Map<String, Object>> views = new ArrayList<>(routes.size());
        for (RouteSnapshot route : routes) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("gatewayNode", route.getGatewayNode());
            item.put("connectionId", route.getConnectionId());
            item.put("deviceId", route.getDeviceId());
            item.put("platformId", route.getPlatformId());
            item.put("heartbeatAt", route.getHeartbeatAt());
            views.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("onlineRouteCount", views.size());
        out.put("onlineRoutes", views);
        return out;
    }
}
