package com.cheeseocean.im.common.core.store.route;

import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 网关在线路由状态存储端口。
 *
 * @author xxxcrel
 */
public interface OnlineRouteService {

    void register(RouteSnapshot snapshot);

    void unregister(String userId, String deviceId, String connectionId);

    List<RouteSnapshot> findByUser(String userId);

    /**
     * 批量查询多个用户的在线路由快照，返回结果按入参去重后的 userId 映射（无在线路由时为空列表）。
     */
    default Map<String, List<RouteSnapshot>> findByUsers(Collection<String> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Map.of();
        }
        Map<String, List<RouteSnapshot>> result = new LinkedHashMap<>();
        for (String userId : userIds) {
            if (userId != null && !userId.isBlank() && !result.containsKey(userId)) {
                List<RouteSnapshot> routes = findByUser(userId);
                result.put(userId, routes == null ? List.of() : routes);
            }
        }
        return result;
    }

    /**
     * 绕过进程本地路由缓存直接查询底层存储，并同步刷新或驱逐对应用户的本地缓存。
     */
    default Map<String, List<RouteSnapshot>> findByUsersFresh(Collection<String> userIds) {
        return findByUsers(userIds);
    }

    /**
     * 立即驱逐指定用户的进程本地路由缓存。
     */
    default void invalidateLocalRoutes(Collection<String> userIds) {
    }

    List<RouteSnapshot> findBySession(String sessionId);
}
