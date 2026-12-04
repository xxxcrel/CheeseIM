package com.cheeseocean.im.common.core.business.repository;

import java.util.List;

/** 设备会话送达高水位持久化 seam。 */
public interface DeviceConversationDeliveryRepository {

    /** 批量更新设备送达高水位入参项。 */
    record DeliveredSeqUpdate(String userId, String deviceId, String conversationId, long deliveredSeq) {
    }

    void updateDeliveredSeq(String userId, String deviceId, String conversationId, long deliveredSeq);

    /**
     * 批量单调推进设备送达高水位，消除 write-behind 逐条 Mongo upsert RTT。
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
}
