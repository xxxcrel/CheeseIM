package com.cheeseocean.im.postmaster.service;

import com.cheeseocean.im.common.api.dto.message.SendMessageReq;
import com.cheeseocean.im.common.api.dto.message.SendMessageResp;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionService;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionService;
import com.cheeseocean.im.common.api.message.MessageSender;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.ops.OpsEmergencyGuard;
import com.cheeseocean.im.common.core.send.IngressMessagePublisher;
import com.cheeseocean.im.common.core.send.MessageContentFilter;
import com.cheeseocean.im.common.core.send.MessageSendPipeline;
import com.cheeseocean.im.common.core.store.idempotency.message.MessageSendInboxStore;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * 统一消息发送 RPC 导出服务，供 {@code postdesk} S2S 代发与 {@code NotificationSender} 系统通知调用。
 *
 * @author xxxcrel
 */
@Service
@DubboService
public class MessageSenderImpl implements MessageSender {

    private final MessageSendPipeline pipeline;

    @DubboReference(check = false, retries = 0)
    private MessageSendPermissionService messageSendPermissionService;

    @DubboReference(check = false, retries = 0)
    private GroupMessageSendPermissionService groupMessageSendPermissionService;

    public MessageSenderImpl(
            QueueAdapter queueAdapter,
            MessageSendInboxStore messageSendInboxStore,
            MessageHistoryRepository messageHistoryRepository,
            ObjectProvider<MessageContentFilter> messageContentFilterProvider,
            ObjectProvider<OpsEmergencyGuard> emergencyGuardProvider) {
        this.pipeline = MessageSendPipeline.forDurableRecovery(
                new IngressMessagePublisher(queueAdapter),
                messageSendInboxStore,
                messageHistoryRepository,
                () -> this.messageSendPermissionService,
                () -> this.groupMessageSendPermissionService,
                messageContentFilterProvider == null ? null : messageContentFilterProvider.getIfAvailable(),
                emergencyGuardProvider == null ? null : emergencyGuardProvider.getIfAvailable());
    }

    @Override
    public SendMessageResp sendMessage(SendMessageReq req) {
        return pipeline.sendMessage(req);
    }
}
