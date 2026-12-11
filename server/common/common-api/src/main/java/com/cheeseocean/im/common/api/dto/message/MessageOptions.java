package com.cheeseocean.im.common.api.dto.message;

import lombok.Data;

import java.io.Serializable;

/**
 * 与 Protobuf 一一对应的消息选项，保留全部字段以兼容已有载荷和指纹。
 *
 * <p>客户端 TCP/WS 上行 {@code CHAT_SEND} 的 {@code options} 由网关统一清空，
 * 仅由服务端默认策略（{@code MessageOptionPolicy}）与内部系统通知（{@code NotificationSender}）写入。
 * 标注为“兼容保留”的字段参与序列化和去重指纹，但服务端不执行独立分支。
 *
 * @author xxxcrel
 */
@Data
public class MessageOptions implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 已执行：postmaster ingress 控制是否分配 seq、落历史与推进会话水位。 */
    private Boolean needHistory;
    /** 兼容保留：参与序列化与指纹，当前不能独立控制会话创建或更新。 */
    private Boolean needConversation;
    /** 已执行：postmaster 热态未读更新与 storage-history 精确未读重算均读取该位。 */
    private Boolean needUnreadCount;
    /** 已执行：postmaster ingress 控制是否发布在线投递与普通群扩散事件。 */
    private Boolean needOnlinePush;
    /** 已执行：发送管线（postoffice/postmaster）按全局/会话免打扰覆写并冻结，postman 门控 OFFLINE_PUSH 并由 postbox 执行离线推送。 */
    private Boolean needOfflinePush;
    /** 兼容保留：参与序列化与指纹，单聊在线发件同步由 postman 独立执行而不受此位控制。 */
    private Boolean senderSync;
    /** 已执行：发送管线跳过单聊好友权限检查，postmaster 分流至 n:/ng:，postman/postbox 透传通知离线推送属性。 */
    private Boolean notification;
    /** 兼容保留：参与序列化与指纹，当前不能独立控制最后消息更新。 */
    private Boolean needLastMessage;

}
