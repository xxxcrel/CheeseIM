package com.cheeseocean.im.common.api.permission;

import lombok.Data;

import java.io.Serializable;
import java.util.List;

/**
 * 群消息发送权限批量请求。
 *
 * <p>发送接入侧（postoffice/postmaster）单条请求传单个 sender；postmaster ingress 消费按同群批次合并 sender 批量查询。</p>
 *
 * @author xxxcrel
 */
@Data
public class GroupMessageSendPermissionRequest implements Serializable {

    private String groupId;
    private List<String> senderIds;
    /**
     * 仅由 {@code GroupFanoutEventListener} 在针对不可变 {@code membershipVersion} 成员页快照做接收者权限交集时设置；
     * 发送侧权限校验必须保持默认 {@code 0L}，确保禁言与发送者资格检查永不短路。
     */
    private long snapshotMembershipVersion;
}
