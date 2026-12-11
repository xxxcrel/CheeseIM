package com.cheeseocean.im.common.api.rpc;

import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;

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
}
