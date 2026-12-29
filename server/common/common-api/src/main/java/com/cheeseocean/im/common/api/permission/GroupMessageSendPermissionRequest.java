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
}
