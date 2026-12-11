package com.cheeseocean.im.common.core.store.route;

import java.util.List;

/**
 * 路由心跳批量持久化端口。
 *
 * @author xxxcrel
 */
public interface OnlineRouteHeartbeatWriter {

    void refreshBatch(List<RouteHeartbeat> heartbeats);
}
