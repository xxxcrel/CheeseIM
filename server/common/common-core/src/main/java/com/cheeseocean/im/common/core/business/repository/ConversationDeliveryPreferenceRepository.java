package com.cheeseocean.im.common.core.business.repository;

import java.util.List;

/**
 * 会话维度投递偏好读模型仓储。
 *
 * @author xxxcrel
 */
public interface ConversationDeliveryPreferenceRepository {

    /**
     * 写入非默认偏好；默认 RECEIVE 会删除冗余读模型记录。
     */
    void setReceiveOptions(List<String> ownerUserIds,
            String conversationId,
            int receiveOption);

    /**
     * 删除指定用户会话的偏好记录。
     */
    void remove(String ownerUserId, String conversationId);

    /**
     * 查询屏蔽该会话的用户 ID（仅 {@code BLOCK}）。
     */
    List<String> findBlockedOwnerUserIds(String conversationId);

    /**
     * 查询抑制离线推送的用户 ID（包含 {@code BLOCK} 与 {@code DO_NOT_DISTURB}）。
     */
    default List<String> findOfflinePushSuppressedOwnerUserIds(String conversationId) {
        return findBlockedOwnerUserIds(conversationId);
    }
}
