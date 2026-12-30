package com.cheeseocean.im.common.api.dto.message;

import lombok.Data;

import java.io.Serializable;

/**
 * 客户端待确认消息的最终状态查询条目。
 *
 * <p>用于 {@code BROKER_ACCEPTED} 后断线/未收到 {@code 7004} 拒绝通知时的终态核对：
 * 已提交历史返回 {@code COMMITTED}，命中拒收记录返回 {@code REJECTED}，否则返回 {@code PENDING}。</p>
 *
 * @author xxxcrel
 */
@Data
public class PendingSendStatusItem implements Serializable {

    private static final long serialVersionUID = 1L;

    public static final String STATUS_COMMITTED = "COMMITTED";
    public static final String STATUS_REJECTED = "REJECTED";
    public static final String STATUS_PENDING = "PENDING";

    private String clientMsgId;
    private String status;
    private String serverMsgId;
    private long seq;
    private int errorCode;
    private long rejectedAt;

    public static PendingSendStatusItem committed(String clientMsgId, String serverMsgId, long seq) {
        PendingSendStatusItem item = new PendingSendStatusItem();
        item.setClientMsgId(clientMsgId);
        item.setStatus(STATUS_COMMITTED);
        item.setServerMsgId(serverMsgId);
        item.setSeq(seq);
        return item;
    }

    public static PendingSendStatusItem rejected(
            String clientMsgId,
            String serverMsgId,
            int errorCode,
            long rejectedAt) {
        PendingSendStatusItem item = new PendingSendStatusItem();
        item.setClientMsgId(clientMsgId);
        item.setStatus(STATUS_REJECTED);
        item.setServerMsgId(serverMsgId);
        item.setErrorCode(errorCode);
        item.setRejectedAt(rejectedAt);
        return item;
    }

    public static PendingSendStatusItem pending(String clientMsgId) {
        PendingSendStatusItem item = new PendingSendStatusItem();
        item.setClientMsgId(clientMsgId);
        item.setStatus(STATUS_PENDING);
        return item;
    }
}
