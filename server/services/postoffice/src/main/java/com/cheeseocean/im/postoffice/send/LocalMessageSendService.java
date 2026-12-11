package com.cheeseocean.im.postoffice.send;

import com.cheeseocean.im.common.api.dto.message.SendMessageReq;
import com.cheeseocean.im.common.api.dto.message.SendMessageResp;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionService;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionRequest;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionResult;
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
import java.util.concurrent.ConcurrentHashMap;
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
 * all-in-one 模式下自动复用进程内仓储。前置 Redis 抢占/权限校验与后置 broker ACK 落盘均运行在
 * 独立有界线程池，不阻塞网关分片线程与 Kafka producer I/O 线程；单聊权限校验支持可配短 TTL L1 缓存。</p>
 *
 * @author xxxcrel
 */
@Component
public class LocalMessageSendService {

    private final MessageSendPipeline pipeline;
    private final Executor prepareExecutor;
    private final Executor completionExecutor;
    private final ExecutorService ownedPreparePool;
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
                createPreparePool(serverProperties),
                createCompletionPool(serverProperties),
                true,
                serverProperties == null ? null : serverProperties.getSendPermissionCache());
    }

    public LocalMessageSendService(
            IngressMessagePublisher ingressMessagePublisher,
            MessageSendInboxStore messageSendInboxStore,
            MessageHistoryRepository messageHistoryRepository) {
        this(ingressMessagePublisher, messageSendInboxStore, messageHistoryRepository,
                null, Runnable::run, false, null);
    }

    public LocalMessageSendService(
            IngressMessagePublisher ingressMessagePublisher,
            MessageSendInboxStore messageSendInboxStore,
            MessageHistoryRepository messageHistoryRepository,
            Executor completionExecutor) {
        this(ingressMessagePublisher, messageSendInboxStore, messageHistoryRepository,
                null, completionExecutor, false, null);
    }

    private LocalMessageSendService(
            IngressMessagePublisher ingressMessagePublisher,
            MessageSendInboxStore messageSendInboxStore,
            MessageHistoryRepository messageHistoryRepository,
            Executor prepareExecutor,
            Executor completionExecutor,
            boolean ownsPools,
            ServerProperties.SendPermissionCacheConfig permissionCacheConfig) {
        MessageSendPermissionService cachedPermissionProxy = createPermissionProxy(permissionCacheConfig);
        this.pipeline = new MessageSendPipeline(
                ingressMessagePublisher,
                messageSendInboxStore,
                messageHistoryRepository,
                () -> cachedPermissionProxy,
                () -> this.groupMessageSendPermissionService);
        this.prepareExecutor = prepareExecutor;
        this.completionExecutor = completionExecutor != null ? completionExecutor : Runnable::run;
        this.ownedPreparePool = ownsPools && prepareExecutor instanceof ExecutorService pool ? pool : null;
        this.ownedCompletionPool = ownsPools && completionExecutor instanceof ExecutorService pool ? pool : null;
    }

    public SendMessageResp sendMessage(SendMessageReq req) {
        return pipeline.sendMessage(req);
    }

    /**
     * 全链路异步发送消息：将前置 Redis 抢占/权限校验与后置 broker ACK 落盘均卸载出分片线程。
     */
    public CompletableFuture<SendMessageResp> sendMessageAsync(SendMessageReq req) {
        return pipeline.sendMessageAsync(req, prepareExecutor, completionExecutor);
    }

    @PreDestroy
    public void shutdown() {
        if (ownedPreparePool != null) {
            ownedPreparePool.shutdown();
        }
        if (ownedCompletionPool != null) {
            ownedCompletionPool.shutdown();
        }
    }

    private MessageSendPermissionService createPermissionProxy(
            ServerProperties.SendPermissionCacheConfig config) {
        if (config == null || !config.isEnabled() || config.getTtlMs() <= 0L || config.getMaxEntries() <= 0) {
            return request -> {
                MessageSendPermissionService delegate = this.messageSendPermissionService;
                return delegate == null ? null : delegate.check(request);
            };
        }
        return new ShortTtlSingleChatPermissionProxy(
                () -> this.messageSendPermissionService,
                config.getTtlMs(),
                config.getMaxEntries());
    }

    private static ThreadPoolExecutor createPreparePool(ServerProperties serverProperties) {
        ServerProperties.BusinessConfig business = serverProperties == null
                ? new ServerProperties.BusinessConfig()
                : serverProperties.getBusiness();
        int threads = business.getActualSendPrepareThreads();
        int capacity = Math.max(1000, business.getSendPrepareQueueCapacity());
        return new ThreadPoolExecutor(
                threads,
                threads,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(capacity),
                new NamedThreadFactory("postoffice-send-prepare-"),
                new ThreadPoolExecutor.AbortPolicy());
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
                new NamedThreadFactory("postoffice-send-completion-"),
                new ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * 有界短 TTL 单聊发送权限缓存代理：仅缓存非拦截的只读结果，拒绝与异常始终直透远端 fail-closed。
     */
    private static final class ShortTtlSingleChatPermissionProxy implements MessageSendPermissionService {

        private final java.util.function.Supplier<MessageSendPermissionService> delegateSupplier;
        private final long ttlMs;
        private final int maxEntries;
        private final ConcurrentHashMap<String, CachedPermission> cache = new ConcurrentHashMap<>();

        private ShortTtlSingleChatPermissionProxy(
                java.util.function.Supplier<MessageSendPermissionService> delegateSupplier,
                long ttlMs,
                int maxEntries) {
            this.delegateSupplier = delegateSupplier;
            this.ttlMs = ttlMs;
            this.maxEntries = maxEntries;
        }

        @Override
        public MessageSendPermissionResult check(MessageSendPermissionRequest request) {
            MessageSendPermissionService delegate = delegateSupplier.get();
            if (delegate == null) {
                return null;
            }
            if (request == null || request.getSenderId() == null || request.getReceiverId() == null) {
                return delegate.check(request);
            }
            String key = request.getSenderId() + "|" + request.getReceiverId() + "|"
                    + (request.getConversationId() == null ? "" : request.getConversationId());
            long now = System.currentTimeMillis();
            CachedPermission cached = cache.get(key);
            if (cached != null && now < cached.expiresAtMillis()) {
                return cached.result();
            }
            MessageSendPermissionResult fresh = delegate.check(request);
            if (isCacheableAllowedResult(fresh)) {
                if (cache.size() >= maxEntries) {
                    evictExpiredOrTrim(now);
                }
                cache.put(key, new CachedPermission(fresh, now + ttlMs));
            } else {
                cache.remove(key);
            }
            return fresh;
        }

        private boolean isCacheableAllowedResult(MessageSendPermissionResult result) {
            if (result == null || result.isBlockedByReceiver()) {
                return false;
            }
            ReceiveOption globalOpt = ReceiveOption.fromCode(result.getGlobalReceiveOption());
            ReceiveOption convOpt = ReceiveOption.fromCode(result.getConversationReceiveOption());
            return globalOpt != ReceiveOption.BLOCK && convOpt != ReceiveOption.BLOCK;
        }

        private void evictExpiredOrTrim(long now) {
            cache.entrySet().removeIf(entry -> entry.getValue().expiresAtMillis() <= now);
            if (cache.size() >= maxEntries) {
                cache.clear();
            }
        }

        private record CachedPermission(MessageSendPermissionResult result, long expiresAtMillis) {
        }
    }

    private static final class NamedThreadFactory implements ThreadFactory {

        private final String prefix;
        private final AtomicInteger sequence = new AtomicInteger();

        private NamedThreadFactory(String prefix) {
            this.prefix = prefix;
        }

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, prefix + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }
}
