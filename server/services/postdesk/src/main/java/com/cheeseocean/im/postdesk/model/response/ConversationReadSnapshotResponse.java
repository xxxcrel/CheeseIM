package com.cheeseocean.im.postdesk.model.response;

import lombok.Data;

/**
 * 会话读写水位快照响应。
 *
 * @author xxxcrel
 */
@Data
public class ConversationReadSnapshotResponse {

    private String conversationId;
    private long readSeq;
    private long maxSeq;
    private long unreadCount;
    private boolean unreadPendingCalibration;
    private long peerDeliveredSeq;
    private long peerReadSeq;
}
