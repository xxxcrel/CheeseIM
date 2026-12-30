package com.cheeseocean.im.common.core.store.rejection;

import java.util.Collection;
import java.util.Map;

/**
 * 群消息入站后权限拒绝的轻量可恢复终态存储端口。
 *
 * <p>仅用于 {@code BROKER_ACCEPTED} 后因权限拒绝且未落历史的发送结果短周期查询，不引入独立 DB 表。</p>
 *
 * @author xxxcrel
 */
public interface SendRejectionStore {

    /**
     * 单条消息拒收记录快照。
     */
    record RejectionRecord(String serverMsgId, int errorCode, long rejectedAt) {
    }

    /**
     * 记录发送者在指定会话内被拒绝的消息终态。
     */
    void recordRejection(
            String senderId,
            String conversationId,
            String clientMsgId,
            String serverMsgId,
            int errorCode,
            long rejectedAt);

    /**
     * 批量查询发送者在指定会话内的拒收记录，返回键为 {@code clientMsgId}。
     */
    Map<String, RejectionRecord> findRejections(
            String senderId,
            String conversationId,
            Collection<String> clientMsgIds);
}
