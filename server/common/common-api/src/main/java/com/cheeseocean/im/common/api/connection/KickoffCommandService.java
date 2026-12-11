package com.cheeseocean.im.common.api.connection;

import com.cheeseocean.im.common.api.dto.user.KickoffCommand;

/**
 * 跨节点连接踢下线指令 RPC 契约。
 *
 * @author xxxcrel
 */
public interface KickoffCommandService {

    void kickoffBySession(KickoffCommand command);

    void kickoffByUser(KickoffCommand command);

    void kickoffByDevice(KickoffCommand command);
}
