package com.cheeseocean.im.common.core.store.route;

import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;

import java.util.List;

/**
 * 网关在线路由状态存储端口。
 */
public interface OnlineRouteService {

    void register(RouteSnapshot snapshot);

    void unregister(String userId, String deviceId, String connectionId);

    List<RouteSnapshot> findByUser(String userId);

    List<RouteSnapshot> findBySession(String sessionId);
}
