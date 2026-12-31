package com.cheeseocean.im.common.api.conversation;

import com.cheeseocean.im.common.api.dto.conversation.DeliveryAckCommand;
import com.cheeseocean.im.common.api.dto.conversation.DeliverySeqUpdate;

import java.util.ArrayList;
import java.util.List;

/**
 * 客户端设备送达高水位服务。
 *
 * @author xxxcrel
 */
public interface DeliveryStateService {

    DeliverySeqUpdate acknowledge(String userId, String deviceId, String conversationId,
            long maxDeliveredSeq, String opId);

    /**
     * 批量确认设备送达高水位，按入参位置一一对应返回结果列表；
     * 无效、缺失或被拒绝的条目在对应位置返回 {@code null}。
     */
    default List<DeliverySeqUpdate> acknowledgeBatch(List<DeliveryAckCommand> commands) {
        if (commands == null || commands.isEmpty()) {
            return List.of();
        }
        List<DeliverySeqUpdate> results = new ArrayList<>(commands.size());
        for (DeliveryAckCommand command : commands) {
            if (command == null) {
                results.add(null);
            } else {
                results.add(acknowledge(
                        command.getUserId(),
                        command.getDeviceId(),
                        command.getConversationId(),
                        command.getMaxDeliveredSeq(),
                        command.getOpId()));
            }
        }
        return results;
    }
}
