package com.cheeseocean.im.postoffice.send;

import com.cheeseocean.im.common.api.dto.message.SendMessageReq;
import com.cheeseocean.im.common.api.dto.message.SendMessageResp;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionDecision;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionRequest;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionResult;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionService;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionRequest;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionResult;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionService;
import com.cheeseocean.im.common.core.cache.BoundedLocalCache;
import com.cheeseocean.im.common.core.concurrent.DaemonThreadFactory;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.ops.OpsEmergencyGuard;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.send.IngressMessagePublisher;
import com.cheeseocean.im.common.core.send.MessageContentFilter;
import com.cheeseocean.im.common.core.send.MessageSendPipeline;
import com.cheeseocean.im.common.core.store.idempotency.message.MessageSendInboxStore;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import jakarta.annotation.PreDestroy;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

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
            ServerProperties serverProperties,
            ObjectProvider<MessageContentFilter> messageContentFilterProvider,
            ObjectProvider<OpsEmergencyGuard> emergencyGuardProvider) {
        this(
                new IngressMessagePublisher(queueAdapter),
                messageSendInboxStore,
                messageHistoryRepositoryProvider.getIfAvailable(),
                createPreparePool(serverProperties),
                createCompletionPool(serverProperties),
                true,
                serverProperties == null ? null : serverProperties.getSendPermissionCache(),
                messageContentFilterProvider == null ? null : messageContentFilterProvider.getIfAvailable(),
                emergencyGuardProvider == null ? null : emergencyGuardProvider.getIfAvailable());
    }

    public LocalMessageSendService(
            IngressMessagePublisher ingressMessagePublisher,
            MessageSendInboxStore messageSendInboxStore,
            MessageHistoryRepository messageHistoryRepository) {
        this(ingressMessagePublisher, messageSendInboxStore, messageHistoryRepository,
                null, Runnable::run, false, null, null, null);
    }

    public LocalMessageSendService(
            IngressMessagePublisher ingressMessagePublisher,
            MessageSendInboxStore messageSendInboxStore,
            MessageHistoryRepository messageHistoryRepository,
            Executor completionExecutor) {
        this(ingressMessagePublisher, messageSendInboxStore, messageHistoryRepository,
                null, completionExecutor, false, null, null, null);
    }

    private LocalMessageSendService(
            IngressMessagePublisher ingressMessagePublisher,
            MessageSendInboxStore messageSendInboxStore,
            MessageHistoryRepository messageHistoryRepository,
            Executor prepareExecutor,
            Executor completionExecutor,
            boolean ownsPools,
            ServerProperties.SendPermissionCacheConfig permissionCacheConfig,
            MessageContentFilter messageContentFilter,
            OpsEmergencyGuard emergencyGuard) {
        MessageSendPermissionService cachedPermissionProxy = createPermissionProxy(permissionCacheConfig);
        GroupMessageSendPermissionService cachedGroupPermissionProxy =
                createGroupPermissionProxy(permissionCacheConfig);
        this.pipeline = new MessageSendPipeline(
                ingressMessagePublisher,
                messageSendInboxStore,
                messageHistoryRepository,
                () -> cachedPermissionProxy,
                () -> cachedGroupPermissionProxy,
                messageContentFilter,
                emergencyGuard);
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

    private GroupMessageSendPermissionService createGroupPermissionProxy(
            ServerProperties.SendPermissionCacheConfig config) {
        if (config == null || !config.isEnabled() || config.getTtlMs() <= 0L || config.getMaxEntries() <= 0) {
            return request -> {
                GroupMessageSendPermissionService delegate = this.groupMessageSendPermissionService;
                return delegate == null ? null : delegate.check(request);
            };
        }
        return new ShortTtlGroupChatPermissionProxy(
                () -> this.groupMessageSendPermissionService,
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
                new DaemonThreadFactory("postoffice-send-prepare-"),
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
                new DaemonThreadFactory("postoffice-send-completion-"),
                new ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * 有界短 TTL 单聊发送权限缓存代理：仅缓存非拦截的只读结果，拒绝与异常始终直透远端 fail-closed。
     */
    private static final class ShortTtlSingleChatPermissionProxy implements MessageSendPermissionService {

        private final Supplier<MessageSendPermissionService> delegateSupplier;
        private final long ttlMs;
        private final BoundedLocalCache<String, MessageSendPermissionResult> cache;
        private final ConcurrentHashMap<String, CompletableFuture<MessageSendPermissionResult>> inFlight =
                new ConcurrentHashMap<>();

        private ShortTtlSingleChatPermissionProxy(
                Supplier<MessageSendPermissionService> delegateSupplier,
                long ttlMs,
                int maxEntries) {
            this.delegateSupplier = delegateSupplier;
            this.ttlMs = ttlMs;
            this.cache = new BoundedLocalCache<>(maxEntries);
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
            MessageSendPermissionResult cached = cache.getIfPresent(key, now);
            if (cached != null) {
                return cached;
            }
            CompletableFuture<MessageSendPermissionResult> created = new CompletableFuture<>();
            CompletableFuture<MessageSendPermissionResult> existing = inFlight.putIfAbsent(key, created);
            if (existing != null) {
                return existing.join();
            }
            try {
                MessageSendPermissionResult fresh = delegate.check(request);
                if (isCacheableAllowedResult(fresh)) {
                    cache.put(key, fresh, jitteredTtl(ttlMs), System.currentTimeMillis());
                } else {
                    cache.invalidate(key);
                }
                created.complete(fresh);
                return fresh;
            } catch (Throwable throwable) {
                created.completeExceptionally(throwable);
                throw throwable;
            } finally {
                inFlight.remove(key, created);
            }
        }

        private boolean isCacheableAllowedResult(MessageSendPermissionResult result) {
            if (result == null || result.isBlockedByReceiver()) {
                return false;
            }
            ReceiveOption globalOpt = ReceiveOption.fromCode(result.getGlobalReceiveOption());
            ReceiveOption convOpt = ReceiveOption.fromCode(result.getConversationReceiveOption());
            return globalOpt != ReceiveOption.BLOCK && convOpt != ReceiveOption.BLOCK;
        }
    }

    /**
     * 有界短 TTL 群聊发送权限 L1 缓存代理：仅缓存允许发送的决策，拒绝与异常始终透传远端 fail-closed。
     */
    private static final class ShortTtlGroupChatPermissionProxy implements GroupMessageSendPermissionService {

        private final Supplier<GroupMessageSendPermissionService> delegateSupplier;
        private final long ttlMs;
        private final BoundedLocalCache<String, CachedGroupPermission> cache;

        private ShortTtlGroupChatPermissionProxy(
                Supplier<GroupMessageSendPermissionService> delegateSupplier,
                long ttlMs,
                int maxEntries) {
            this.delegateSupplier = delegateSupplier;
            this.ttlMs = ttlMs;
            this.cache = new BoundedLocalCache<>(maxEntries);
        }

        @Override
        public GroupMessageSendPermissionResult check(GroupMessageSendPermissionRequest request) {
            GroupMessageSendPermissionService delegate = delegateSupplier.get();
            if (delegate == null) {
                return null;
            }
            if (request == null || request.getGroupId() == null || request.getGroupId().isBlank()
                    || request.getSenderIds() == null || request.getSenderIds().isEmpty()) {
                return delegate.check(request);
            }
            String groupId = request.getGroupId();
            List<String> senderIds = request.getSenderIds();
            long now = System.currentTimeMillis();
            Map<String, GroupMessageSendPermissionDecision> resolved = new LinkedHashMap<>(senderIds.size());
            List<String> cachedSenders = new ArrayList<>();
            List<String> missedSenders = new ArrayList<>();
            GroupTypeEnum cachedGroupType = null;
            Long cachedMembershipVersion = null;
            boolean cachedVersionConflict = false;

            for (String senderId : senderIds) {
                if (senderId == null || senderId.isBlank()) {
                    continue;
                }
                CachedGroupPermission entry = cache.getIfPresent(cacheKey(groupId, senderId), now);
                if (entry != null) {
                    if (cachedMembershipVersion == null) {
                        cachedMembershipVersion = entry.membershipVersion();
                        cachedGroupType = entry.groupType();
                    } else if (cachedMembershipVersion != entry.membershipVersion()
                            || cachedGroupType != entry.groupType()) {
                        cachedVersionConflict = true;
                    }
                    resolved.put(senderId, entry.decision());
                    cachedSenders.add(senderId);
                } else {
                    missedSenders.add(senderId);
                }
            }

            if (!cachedVersionConflict && missedSenders.isEmpty()
                    && cachedGroupType != null && cachedMembershipVersion != null) {
                return buildResult(groupId, cachedGroupType, cachedMembershipVersion, resolved);
            }

            // 缓存存在跨版本冲突时禁止 Math.max 合并，直接整组回源权威 postbook。
            List<String> querySenders = (cachedVersionConflict || missedSenders.isEmpty()) ? senderIds : missedSenders;
            GroupMessageSendPermissionRequest downstreamRequest = new GroupMessageSendPermissionRequest();
            downstreamRequest.setGroupId(groupId);
            downstreamRequest.setSenderIds(querySenders);
            GroupMessageSendPermissionResult fresh = delegate.check(downstreamRequest);
            if (fresh == null) {
                return null;
            }
            if (fresh.getGroupType() != null) {
                // 若回源结果版本或群类型已变更，禁止将旧版本缓存允许结果合并进新版本快照，改为全量重查。
                if (!cachedVersionConflict && !cachedSenders.isEmpty()
                        && (cachedMembershipVersion == null
                                || cachedMembershipVersion != fresh.getMembershipVersion()
                                || cachedGroupType != fresh.getGroupType())) {
                    for (String staleSender : cachedSenders) {
                        cache.invalidate(cacheKey(groupId, staleSender));
                    }
                    GroupMessageSendPermissionRequest fullRequest = new GroupMessageSendPermissionRequest();
                    fullRequest.setGroupId(groupId);
                    fullRequest.setSenderIds(senderIds);
                    fresh = delegate.check(fullRequest);
                    if (fresh == null) {
                        return null;
                    }
                    resolved.clear();
                    querySenders = senderIds;
                }
                long ttl = jitteredTtl(ttlMs);
                for (String senderId : querySenders) {
                    GroupMessageSendPermissionDecision decision = fresh.decisionFor(senderId);
                    String key = cacheKey(groupId, senderId);
                    if (decision != null && decision.isAllowed()) {
                        cache.put(key, new CachedGroupPermission(
                                fresh.getGroupType(), fresh.getMembershipVersion(), decision), ttl, now);
                    } else {
                        cache.invalidate(key);
                    }
                    if (decision != null) {
                        resolved.put(senderId, decision);
                    }
                }
                return buildResult(
                        fresh.getGroupId(),
                        fresh.getGroupType(),
                        fresh.getMembershipVersion(),
                        resolved);
            }
            return fresh;
        }

        private static GroupMessageSendPermissionResult buildResult(
                String groupId,
                GroupTypeEnum groupType,
                long membershipVersion,
                Map<String, GroupMessageSendPermissionDecision> decisions) {
            GroupMessageSendPermissionResult result = new GroupMessageSendPermissionResult();
            result.setGroupId(groupId);
            result.setGroupType(groupType);
            result.setMembershipVersion(membershipVersion);
            result.setDecisions(new ArrayList<>(decisions.values()));
            return result;
        }

        private static String cacheKey(String groupId, String senderId) {
            return groupId + "|" + senderId;
        }

        private record CachedGroupPermission(
                GroupTypeEnum groupType,
                long membershipVersion,
                GroupMessageSendPermissionDecision decision) {
        }
    }

    private static long jitteredTtl(long baseTtlMs) {
        if (baseTtlMs <= 5L) {
            return baseTtlMs;
        }
        long jitterBound = Math.max(1L, baseTtlMs / 5L);
        return baseTtlMs + ThreadLocalRandom.current().nextLong(jitterBound + 1L);
    }
}
