package com.cheeseocean.im.postoffice.service;

import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;

import java.util.List;

public interface OnlineRouteService {

    void register(RouteSnapshot snapshot);

    void unregister(String userId, String deviceId, String connectionId);

    List<RouteSnapshot> findByUser(String userId);

    List<RouteSnapshot> findBySession(String sessionId);
}
