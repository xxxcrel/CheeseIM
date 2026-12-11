package com.cheeseocean.im.common.api.route;

import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;

import java.util.List;

/**
 * 用户在线路由查询 RPC 契约。
 *
 * @author xxxcrel
 */
public interface OnlineRouteQueryService {

    List<RouteSnapshot> findByUser(String userId);
}
