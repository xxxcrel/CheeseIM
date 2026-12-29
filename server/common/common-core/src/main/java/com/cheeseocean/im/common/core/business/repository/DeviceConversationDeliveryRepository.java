package com.cheeseocean.im.common.core.business.repository;

import java.util.List;
import java.util.Map;

/**
 * 设备会话送达高水位持久化端口。
 *
 * @author xxxcrel
 */
public interface DeviceConversationDeliveryRepository {

    /** 批量更新设备送达高水位入参项。 */
    record DeliveredSeqUpdate(String userId, String deviceId, String conversationId, long deliveredSeq) {
    }

    /** 按 (userId, conversationId) 查询跨设备最高送达水位的条件项。 */
    record UserConversationQuery(String userId, String conversationId) {
    }

    void updateDeliveredSeq(String userId, String deviceId, String conversationId, long deliveredSeq);

    /** 按用户、设备、会话读取已持久化的送达水位，无记录时返回 0。 */
    long findDeliveredSeq(String userId, String deviceId, String conversationId);

    /**
     * 批量单调推进设备送达高水位。
     */
    default void updateDeliveredSeqBatch(List<DeliveredSeqUpdate> updates) {
        if (updates == null || updates.isEmpty()) {
            return;
        }
        for (DeliveredSeqUpdate update : updates) {
            if (update != null) {
                updateDeliveredSeq(update.userId(), update.deviceId(), update.conversationId(), update.deliveredSeq());
            }
        }
    }

    /**
     * 批量查询指定 (userId, conversationId) 跨设备最大 deliveredSeq，返回 key 为 conversationId 的映射（无记录可省略）。
     */
    default Map<String, Long> findMaxDeliveredSeqByUserConversations(List<UserConversationQuery> queries) {
        return Map.of();
    }
}
