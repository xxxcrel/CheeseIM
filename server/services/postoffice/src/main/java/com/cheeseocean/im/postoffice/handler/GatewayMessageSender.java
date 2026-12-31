package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.dto.message.SendMessageReq;
import com.cheeseocean.im.common.api.dto.message.SendMessageResp;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionDecision;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionRequest;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionResult;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionService;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionRequest;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionResult;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionService;
import com.cheeseocean.im.common.core.cache.BoundedLocalCache;
import com.cheeseocean.im.common.core.concurrent.DaemonThreadFactory;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import com.cheeseocean.im.common.core.ops.OpsEmergencyGuard;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.send.IngressMessagePublisher;
import com.cheeseocean.im.common.core.send.MessageContentFilter;
import com.cheeseocean.im.common.core.send.MessageSendPipeline;
import com.cheeseocean.im.postoffice.config.PostOfficeProperties;
import jakarta.annotation.PreDestroy;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 网关上行消息发送器，基于 {@link MessageSendPipeline} 执行异步发送编排。
 *
 * <p>前置内容过滤/权限校验、确定性 {@code serverMsgId} 生成与非阻塞入队运行在独立有界线程池，
 * 避免阻塞网关命令分片线程；取得 broker ACK 后仅执行纯内存指标打点与响应构造（零阻塞 I/O），
 * 直接在回调中完成并交 Netty {@code writeAndFlush} 异步写回；单聊与群聊权限校验支持可配短 TTL L1 缓存。</p>
 *
 * @author xxxcrel
 */
@Component
public class GatewayMessageSender {

    private static final String EVENT_SEND_PREPARE_QUEUE_FULL = "send_prepare_queue_full";
    private static final String EVENT_SEND_PREPARE_QUEUE_TIMEOUT = "send_prepare_queue_timeout";

    private final MessageSendPipeline pipeline;
    private final PostOfficeProperties.BusinessConfig businessConfig;
    private final ThreadPoolExecutor prepareExecutor;
    private final int prepareQueueCapacity;

    @DubboReference(check = false, retries = 0)
    private MessageSendPermissionService messageSendPermissionService;

    @DubboReference(check = false, retries = 0)
    private GroupMessageSendPermissionService groupMessageSendPermissionService;

    public GatewayMessageSender(
            QueueAdapter queueAdapter,
            PostOfficeProperties serverProperties,
            ObjectProvider<MessageContentFilter> messageContentFilterProvider,
            ObjectProvider<OpsEmergencyGuard> emergencyGuardProvider) {
        PostOfficeProperties.SendPermissionCacheConfig cacheConfig = serverProperties == null
                ? null
                : serverProperties.getSendPermissionCache();
        MessageSendPermissionService cachedPermissionProxy = new ShortTtlSingleChatPermissionProxy(
                () -> this.messageSendPermissionService,
                cacheConfig);
        GroupMessageSendPermissionService cachedGroupPermissionProxy = new ShortTtlGroupChatPermissionProxy(
                () -> this.groupMessageSendPermissionService,
                cacheConfig);
        this.pipeline = MessageSendPipeline.forGateway(
                new IngressMessagePublisher(queueAdapter),
                () -> cachedPermissionProxy,
                () -> cachedGroupPermissionProxy,
                messageContentFilterProvider == null ? null : messageContentFilterProvider.getIfAvailable(),
                emergencyGuardProvider == null ? null : emergencyGuardProvider.getIfAvailable());
        PostOfficeProperties.BusinessConfig business = serverProperties == null
                ? new PostOfficeProperties.BusinessConfig()
                : serverProperties.getBusiness();
        this.businessConfig = business;
        this.prepareQueueCapacity = Math.max(1, business.getSendPrepareQueueCapacity());
        this.prepareExecutor = createPreparePool(business, this.prepareQueueCapacity);
        ImMetrics.registerSendPrepareQueueGauges(this::sendPrepareQueued, this::sendPrepareQueueCapacity);
    }

    /**
     * 全链路异步发送消息：将前置内容过滤/权限校验、确定性 {@code serverMsgId} 生成与非阻塞入队卸载出命令分片线程，
     * 并在有界 {@code send-prepare} 队列满载或排队超时时快速失败返回 {@link ErrorCode#SERVICE_UNAVAILABLE}；
     * broker ACK 返回后直接内联完成纯内存响应构造。
     */
    public CompletableFuture<SendMessageResp> sendMessageAsync(SendMessageReq req) {
        long enqueuedAtNanos = System.nanoTime();
        CompletableFuture<SendMessageResp> resultFuture = new CompletableFuture<>();
        try {
            prepareExecutor.execute(() -> runPreparedSend(req, enqueuedAtNanos, resultFuture));
        } catch (RejectedExecutionException rejected) {
            ImMetrics.gatewayEvent(EVENT_SEND_PREPARE_QUEUE_FULL);
            ImMetrics.chatSend(OpsConstants.RESULT_REJECTED);
            ImMetrics.messageStageLatency(
                    OpsConstants.STAGE_GATEWAY_INGRESS,
                    Math.max(0L, System.nanoTime() - enqueuedAtNanos));
            return CompletableFuture.failedFuture(rejected);
        }
        return resultFuture;
    }

    /**
     * 返回当前 {@code send-prepare} 线程池排队任务数。
     */
    public int sendPrepareQueued() {
        return prepareExecutor.getQueue().size();
    }

    /**
     * 返回当前 {@code send-prepare} 线程池有界队列容量。
     */
    public int sendPrepareQueueCapacity() {
        return prepareQueueCapacity;
    }

    @PreDestroy
    public void shutdown() {
        prepareExecutor.shutdown();
    }

    private void runPreparedSend(
            SendMessageReq req,
            long enqueuedAtNanos,
            CompletableFuture<SendMessageResp> resultFuture) {
        try {
            long waitNanos = Math.max(0L, System.nanoTime() - enqueuedAtNanos);
            ImMetrics.sendPrepareQueueWait(waitNanos);
            long maxWaitMs = businessConfig.getSendPrepareMaxWaitMs();
            if (maxWaitMs > 0L && waitNanos > TimeUnit.MILLISECONDS.toNanos(maxWaitMs)) {
                ImMetrics.gatewayEvent(EVENT_SEND_PREPARE_QUEUE_TIMEOUT);
                ImMetrics.chatSend(OpsConstants.RESULT_SERVICE_UNAVAILABLE);
                ImMetrics.messageStageLatency(OpsConstants.STAGE_GATEWAY_INGRESS, waitNanos);
                resultFuture.completeExceptionally(
                        new SendPrepareOverloadException("Send prepare queue wait timeout"));
                return;
            }
            pipeline.sendMessageAsync(req, null, null).whenComplete((resp, throwable) -> {
                if (throwable != null) {
                    resultFuture.completeExceptionally(throwable);
                } else {
                    resultFuture.complete(resp);
                }
            });
        } catch (Throwable throwable) {
            resultFuture.completeExceptionally(throwable);
        }
    }

    private static ThreadPoolExecutor createPreparePool(
            PostOfficeProperties.BusinessConfig business,
            int capacity) {
        int threads = business.getActualSendPrepareThreads();
        return new ThreadPoolExecutor(
                threads,
                threads,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(capacity),
                new DaemonThreadFactory("postoffice-send-prepare-"),
                (task, executor) -> {
                    throw new FastRejectedExecutionException("Send prepare queue full");
                });
    }

    /**
     * 轻量无堆栈过载异常，避免 {@code send-prepare} 排队超时风暴下反复抓取调用栈放大 CPU 开销。
     */
    private static final class SendPrepareOverloadException extends BusinessException {

        private static final long serialVersionUID = 1L;

        private SendPrepareOverloadException(String message) {
            super(ErrorCode.SERVICE_UNAVAILABLE, message);
        }

        @Override
        public Throwable fillInStackTrace() {
            return this;
        }
    }

    /**
     * 轻量无堆栈队列拒绝异常，保持 {@link RejectedExecutionException} 语义并规避满载期堆栈采集开销。
     */
    private static final class FastRejectedExecutionException extends RejectedExecutionException {

        private static final long serialVersionUID = 1L;

        private FastRejectedExecutionException(String message) {
            super(message);
        }

        @Override
        public Throwable fillInStackTrace() {
            return this;
        }
    }

    /**
     * 有界短 TTL 单聊发送权限缓存代理：仅缓存非拦截的只读结果，拒绝与异常始终直透远端 fail-closed。
     */
    private static final class ShortTtlSingleChatPermissionProxy implements MessageSendPermissionService {

        private final Supplier<MessageSendPermissionService> delegateSupplier;
        private final PostOfficeProperties.SendPermissionCacheConfig config;
        private final BoundedLocalCache<String, MessageSendPermissionResult> cache;
        private final ConcurrentHashMap<String, CompletableFuture<MessageSendPermissionResult>> inFlight =
                new ConcurrentHashMap<>();

        private ShortTtlSingleChatPermissionProxy(
                Supplier<MessageSendPermissionService> delegateSupplier,
                PostOfficeProperties.SendPermissionCacheConfig config) {
            this.delegateSupplier = delegateSupplier;
            this.config = config;
            int maxEntries = config != null && config.getMaxEntries() > 0 ? config.getMaxEntries() : 100_000;
            this.cache = new BoundedLocalCache<>(maxEntries);
        }

        @Override
        public MessageSendPermissionResult check(MessageSendPermissionRequest request) {
            MessageSendPermissionService delegate = delegateSupplier.get();
            if (delegate == null) {
                return null;
            }
            if (isCacheDisabled(config)
                    || request == null || request.getSenderId() == null || request.getReceiverId() == null) {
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
                long activeTtlMs = activeTtlMillis(config);
                if (activeTtlMs > 0L && isCacheableAllowedResult(fresh)) {
                    cache.put(key, fresh, jitteredTtl(activeTtlMs), System.currentTimeMillis());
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
        private final PostOfficeProperties.SendPermissionCacheConfig config;
        private final BoundedLocalCache<String, CachedGroupPermission> cache;

        private ShortTtlGroupChatPermissionProxy(
                Supplier<GroupMessageSendPermissionService> delegateSupplier,
                PostOfficeProperties.SendPermissionCacheConfig config) {
            this.delegateSupplier = delegateSupplier;
            this.config = config;
            int maxEntries = config != null && config.getMaxEntries() > 0 ? config.getMaxEntries() : 100_000;
            this.cache = new BoundedLocalCache<>(maxEntries);
        }

        @Override
        public GroupMessageSendPermissionResult check(GroupMessageSendPermissionRequest request) {
            GroupMessageSendPermissionService delegate = delegateSupplier.get();
            if (delegate == null) {
                return null;
            }
            if (isCacheDisabled(config)
                    || request == null || request.getGroupId() == null || request.getGroupId().isBlank()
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
                long activeTtlMs = activeTtlMillis(config);
                long ttl = activeTtlMs > 0L ? jitteredTtl(activeTtlMs) : 0L;
                long writeTime = System.currentTimeMillis();
                for (String senderId : querySenders) {
                    GroupMessageSendPermissionDecision decision = fresh.decisionFor(senderId);
                    String key = cacheKey(groupId, senderId);
                    if (ttl > 0L && decision != null && decision.isAllowed()) {
                        cache.put(key, new CachedGroupPermission(
                                fresh.getGroupType(), fresh.getMembershipVersion(), decision), ttl, writeTime);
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

    private static boolean isCacheDisabled(PostOfficeProperties.SendPermissionCacheConfig config) {
        return config == null || !config.isEnabled() || config.getTtlMs() <= 0L || config.getMaxEntries() <= 0;
    }

    private static long activeTtlMillis(PostOfficeProperties.SendPermissionCacheConfig config) {
        return isCacheDisabled(config) ? 0L : config.getTtlMs();
    }

    private static long jitteredTtl(long baseTtlMs) {
        if (baseTtlMs <= 5L) {
            return baseTtlMs;
        }
        long jitterBound = Math.max(1L, baseTtlMs / 5L);
        return baseTtlMs + ThreadLocalRandom.current().nextLong(jitterBound + 1L);
    }
}
