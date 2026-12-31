package com.cheeseocean.im.common.api.permission;

import java.util.ArrayList;
import java.util.List;

/**
 * 消息发送权限聚合服务。
 *
 * <p>由 business 提供，发送管线（postoffice/postmaster）在发送热路径一次性获取黑名单、
 * 用户级接收选项与会话级接收选项。</p>
 *
 * @author xxxcrel
 */
public interface MessageSendPermissionService {

    MessageSendPermissionResult check(MessageSendPermissionRequest request);

    /**
     * 批量校验单聊消息发送权限，按入参位置一一对应返回与 {@code requests.size()} 等长的结果列表；
     * 入参为 {@code null} 的条目在对应位置返回 {@code null}。
     */
    default List<MessageSendPermissionResult> checkBatch(List<MessageSendPermissionRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            return List.of();
        }
        List<MessageSendPermissionResult> results = new ArrayList<>(requests.size());
        for (MessageSendPermissionRequest request : requests) {
            results.add(request == null ? null : check(request));
        }
        return results;
    }
}
