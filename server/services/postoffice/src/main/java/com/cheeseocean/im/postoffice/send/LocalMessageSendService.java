package com.cheeseocean.im.postoffice.send;

import com.cheeseocean.im.common.api.dto.message.SendMessageReq;
import com.cheeseocean.im.common.api.dto.message.SendMessageResp;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionService;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionService;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.send.IngressMessagePublisher;
import com.cheeseocean.im.common.core.send.MessageSendPipeline;
import com.cheeseocean.im.common.core.store.idempotency.message.MessageSendInboxStore;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 网关本地消息发送接入服务，直接嵌入 {@link MessageSendPipeline} 消除网关到接入层的跨进程 Dubbo 跳数。
 *
 * <p>独立部署时 {@code MessageHistoryRepository} 为空，保持 {@code postoffice} 零 MongoDB 依赖；
 * all-in-one 模式下自动复用进程内仓储。</p>
 */
@Component
public class LocalMessageSendService {

    private final MessageSendPipeline pipeline;

    @DubboReference(check = false, retries = 0)
    private MessageSendPermissionService messageSendPermissionService;

    @DubboReference(check = false, retries = 0)
    private GroupMessageSendPermissionService groupMessageSendPermissionService;

    @Autowired
    public LocalMessageSendService(
            QueueAdapter queueAdapter,
            MessageSendInboxStore messageSendInboxStore,
            ObjectProvider<MessageHistoryRepository> messageHistoryRepositoryProvider) {
        this(
                new IngressMessagePublisher(queueAdapter),
                messageSendInboxStore,
                messageHistoryRepositoryProvider.getIfAvailable());
    }

    public LocalMessageSendService(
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

    public SendMessageResp sendMessage(SendMessageReq req) {
        return pipeline.sendMessage(req);
    }
}
