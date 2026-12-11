package com.cheeseocean.im.postmaster.service;

import com.cheeseocean.im.common.api.dto.message.SendMessageReq;
import com.cheeseocean.im.common.api.dto.message.SendMessageResp;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionService;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionService;
import com.cheeseocean.im.common.api.rpc.MessageSender;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.send.IngressMessagePublisher;
import com.cheeseocean.im.common.core.send.MessageSendPipeline;
import com.cheeseocean.im.common.core.store.idempotency.message.MessageSendInboxStore;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 统一消息发送 RPC 导出服务，供 {@code api-server} S2S 代发与 {@code NotificationSender} 系统通知调用。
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

    @Autowired
    public MessageSenderImpl(
            QueueAdapter queueAdapter,
            MessageSendInboxStore messageSendInboxStore,
            MessageHistoryRepository messageHistoryRepository) {
        this(new IngressMessagePublisher(queueAdapter), messageSendInboxStore, messageHistoryRepository);
    }

    public MessageSenderImpl(
            IngressMessagePublisher ingressMessagePublisher,
            MessageSendInboxStore messageSendInboxStore,
            MessageHistoryRepository messageHistoryRepository) {
        this.pipeline = new MessageSendPipeline(
                ingressMessagePublisher,
                messageSendInboxStore,
                messageHistoryRepository,
                () -> this.messageSendPermissionService,
                () -> this.groupMessageSendPermissionService);
    }

    public MessageSenderImpl(
            IngressMessagePublisher ingressMessagePublisher,
            MessageSendInboxStore messageSendInboxStore) {
        this(ingressMessagePublisher, messageSendInboxStore, null);
    }

    @Override
    public SendMessageResp sendMessage(SendMessageReq req) {
        return pipeline.sendMessage(req);
    }
}
