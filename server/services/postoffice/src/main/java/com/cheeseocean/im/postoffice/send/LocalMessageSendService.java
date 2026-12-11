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
import com.cheeseocean.im.postoffice.config.ServerProperties;
import jakarta.annotation.PreDestroy;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 网关本地消息发送接入服务，直接嵌入 {@link MessageSendPipeline} 消除网关到接入层的跨进程 Dubbo 跳数。
 *
 * <p>独立部署时 {@code MessageHistoryRepository} 为空，保持 {@code postoffice} 零 MongoDB 依赖；
 * all-in-one 模式下自动复用进程内仓储。异步发送的 broker ACK 后置回调使用独立有界线程池，
 * 避免在 Kafka producer I/O 线程上执行 Redis {@code markAccepted}/{@code release}。</p>
 *
 * @author xxxcrel
 */
@Component
public class LocalMessageSendService {

    private final MessageSendPipeline pipeline;
    private final Executor completionExecutor;
    private final ExecutorService ownedCompletionPool;

    @DubboReference(check = false, retries = 0)
    private MessageSendPermissionService messageSendPermissionService;

    @DubboReference(check = false, retries = 0)
    private GroupMessageSendPermissionService groupMessageSendPermissionService;

    @Autowired
    public LocalMessageSendService(
            QueueAdapter queueAdapter,
            MessageSendInboxStore messageSendInboxStore,
            ObjectProvider<MessageHistoryRepository> messageHistoryRepositoryProvider,
            ServerProperties serverProperties) {
        this(
                new IngressMessagePublisher(queueAdapter),
                messageSendInboxStore,
                messageHistoryRepositoryProvider.getIfAvailable(),
                createCompletionPool(serverProperties),
                true);
    }

    public LocalMessageSendService(
            IngressMessagePublisher ingressMessagePublisher,
            MessageSendInboxStore messageSendInboxStore,
            MessageHistoryRepository messageHistoryRepository) {
        this(ingressMessagePublisher, messageSendInboxStore, messageHistoryRepository, Runnable::run, false);
    }

    public LocalMessageSendService(
            IngressMessagePublisher ingressMessagePublisher,
            MessageSendInboxStore messageSendInboxStore,
            MessageHistoryRepository messageHistoryRepository,
            Executor completionExecutor) {
        this(ingressMessagePublisher, messageSendInboxStore, messageHistoryRepository, completionExecutor, false);
    }

    private LocalMessageSendService(
            IngressMessagePublisher ingressMessagePublisher,
            MessageSendInboxStore messageSendInboxStore,
            MessageHistoryRepository messageHistoryRepository,
            Executor completionExecutor,
            boolean ownsPool) {
        this.pipeline = new MessageSendPipeline(
                ingressMessagePublisher,
                messageSendInboxStore,
                messageHistoryRepository,
                () -> this.messageSendPermissionService,
                () -> this.groupMessageSendPermissionService);
        this.completionExecutor = completionExecutor != null ? completionExecutor : Runnable::run;
        this.ownedCompletionPool = ownsPool && completionExecutor instanceof ExecutorService pool ? pool : null;
    }

    public SendMessageResp sendMessage(SendMessageReq req) {
        return pipeline.sendMessage(req);
    }

    /**
     * 异步发送消息：不阻塞 {@code BusinessMessageExecutor} 分片线程等待 Kafka broker ACK。
     */
    public CompletableFuture<SendMessageResp> sendMessageAsync(SendMessageReq req) {
        return pipeline.sendMessageAsync(req, completionExecutor);
    }

    @PreDestroy
    public void shutdown() {
        if (ownedCompletionPool != null) {
            ownedCompletionPool.shutdown();
        }
    }

    private static ThreadPoolExecutor createCompletionPool(ServerProperties serverProperties) {
        ServerProperties.BusinessConfig business = serverProperties == null
                ? new ServerProperties.BusinessConfig()
                : serverProperties.getBusiness();
        int threads = business.getActualSendCompletionThreads();
        int capacity = Math.max(1000, business.getSendCompletionQueueCapacity());
        return new ThreadPoolExecutor(
                threads,
                threads,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(capacity),
                new CompletionThreadFactory(),
                new ThreadPoolExecutor.AbortPolicy());
    }

    private static final class CompletionThreadFactory implements ThreadFactory {

        private final AtomicInteger sequence = new AtomicInteger();

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "postoffice-send-completion-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }
}
