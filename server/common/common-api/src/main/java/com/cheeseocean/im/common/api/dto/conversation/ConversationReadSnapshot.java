package com.cheeseocean.im.common.api.dto.conversation;

import lombok.Data;

import java.io.Serializable;

/**
 * 用户视角下的会话读写水位快照。
 *
 * @author xxxcrel
 */
@Data
public class ConversationReadSnapshot implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 会话 ID。
     */
    private String conversationId;
    /**
     * 用户已读位点。
     */
    private long readSeq;
    /**
     * 当前服务端最大消息位点。
     */
    private long maxSeq;
    /**
     * 当前未读数。
     */
    private long unreadCount;
    /**
     * 标识当前未读数是否因冷回源预算耗尽或扫描期间状态变更而处于待校准状态（非精确值）。
     */
    private boolean unreadPendingCalibration;
    /** 单聊对端跨设备最高已送达位点（群聊或无送达记录时为 0）。 */
    private long peerDeliveredSeq;
    /** 单聊对端跨设备最高已读位点（群聊或无已读记录时为 0）。 */
    private long peerReadSeq;
}
