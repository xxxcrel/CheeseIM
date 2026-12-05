package com.cheeseocean.im.postman.service;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.PushOutcomeType;
import com.cheeseocean.im.postman.entity.OfflinePushConfig;
import com.cheeseocean.im.postman.entity.OfflinePushResult;

import java.util.List;

/**
 * 离线推送服务接口。
 */
public interface OfflinePushService {

    /**
     * 在途厂商调用在批次超时后才结束时的延迟结果回调。
     */
    @FunctionalInterface
    interface LateSettlementCallback {
        void onSettled(String userId, PushOutcomeType outcome, String errorMessage);
    }

    /**
     * 推送消息给多个用户。
     */
    OfflinePushResult pushMessageToUsers(Message message, List<String> targetUsers);

    /**
     * 推送消息给单个用户。
     */
    OfflinePushResult pushMessageToUser(Message message, String userID);

    /**
     * 推送消息给单个用户，并在批次超时后异步收敛模糊在途结果时通知调用方。
     */
    default OfflinePushResult pushMessageToUser(Message message,
                                                String userID,
                                                LateSettlementCallback lateSettlementCallback) {
        return pushMessageToUser(message, userID);
    }

    /**
     * 检查用户是否启用离线推送。
     */
    boolean isOfflinePushEnabled(String userID);

    /**
     * 获取用户离线推送配置。
     */
    OfflinePushConfig getUserOfflinePushConfig(String userID);
}
