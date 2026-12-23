package com.cheeseocean.im.common.api.dispatch;

import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;

import java.util.ArrayList;
import java.util.List;

/**
 * 控制通知的跨节点在线投递入口。
 *
 * <p>实现只向请求指定用户的在线连接投递，不触发离线推送。
 *
 * @author xxxcrel
 */
public interface ControlNotificationDispatcher {

    /**
     * @return 至少一个目标网关节点成功投递时返回 {@code true}
     */
    boolean dispatch(ControlNotificationReq request);

    /**
     * 批量跨节点在线投递控制通知，返回结果列表与入参 {@code requests} 一一对应。
     *
     * <p>用于私聊双向通知与群撤回多目标通知，消除按成员串行 RPC 与逐用户 Redis 路由查询。</p>
     */
    default List<Boolean> dispatchBatch(List<ControlNotificationReq> requests) {
        if (requests == null || requests.isEmpty()) {
            return List.of();
        }
        List<Boolean> results = new ArrayList<>(requests.size());
        for (ControlNotificationReq request : requests) {
            results.add(dispatch(request));
        }
        return results;
    }
}
