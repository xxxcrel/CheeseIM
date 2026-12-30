package com.cheeseocean.im.postman.listener;

import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.enums.OfflinePushTriggerReason;
import com.cheeseocean.im.common.api.event.OfflinePushEvent;
import com.cheeseocean.im.common.api.protocol.ProtoOfflinePushEventMapper;
import com.cheeseocean.im.common.api.route.OnlineRouteQueryService;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import com.cheeseocean.im.common.core.queue.BatchMessageProcessingException;
import com.cheeseocean.im.common.core.queue.annotation.QueueListener;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import com.cheeseocean.im.postman.entity.PushResult;
import com.cheeseocean.im.postman.service.impl.MessagePushServiceImpl;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;

/**
 * {@code OFFLINE_PUSH} 队列消费者，归属独立离线邮递员离线推送服务 {@code postman}。
 *
 * <p>支持批量消费、批量在线路由复检与有界并发厂商派发；仅对成功或业务抑制结果正常返回，
 * 可重试失败、模糊结果与最终失败均显式抛出交由队列重试或转入 DLT。</p>
 *
 * @author xxxcrel
 */
@Component
public class OfflinePushEventListener {

    private final MessagePushServiceImpl messagePushService;
    private final OnlineRouteService onlineRouteService;
    private final Executor offlinePushExecutor;

    @DubboReference(check = false)
    private OnlineRouteQueryService onlineRouteQueryService;

    public OfflinePushEventListener(
            MessagePushServiceImpl messagePushService,
            ObjectProvider<OnlineRouteService> onlineRouteServiceProvider,
            @Qualifier("offlinePushBatchExecutor") ObjectProvider<Executor> offlinePushExecutorProvider) {
        this.messagePushService = messagePushService;
        this.onlineRouteService = onlineRouteServiceProvider == null ? null : onlineRouteServiceProvider.getIfAvailable();
        this.offlinePushExecutor = offlinePushExecutorProvider == null ? null : offlinePushExecutorProvider.getIfAvailable();
    }

    @QueueListener(
            topic = TopicNames.OFFLINE_PUSH,
            group = "push-offline",
            batch = true,
            batchSize = 100,
            batchIntervalMs = 5,
            groupByKey = false)
    public void onBatch(List<byte[]> payloads) {
        if (payloads == null || payloads.isEmpty()) {
            return;
        }
        if (payloads.size() == 1) {
            onMessage(payloads.get(0));
            return;
        }
        List<OfflinePushEvent> events = new ArrayList<>(payloads.size());
        for (int i = 0; i < payloads.size(); i++) {
            try {
                events.add(ProtoOfflinePushEventMapper.parse(payloads.get(i)));
            } catch (IOException exception) {
                // 毒消息前已解析的有效事件先落执行再抛出不可重试异常，避免连带丢失前序正常推送。
                if (!events.isEmpty()) {
                    handleBatch(events);
                }
                throw BatchMessageProcessingException.nonRetryable(
                        i, "Malformed offline push protobuf payload at index=" + i, exception);
            }
        }
        long startedAt = ImMetrics.startTimer();
        handleBatch(events);
        ImMetrics.messageStageLatency(OpsConstants.STAGE_OFFLINE_PUSH, System.nanoTime() - startedAt);
    }

    public void onMessage(byte[] payload) {
        long startedAt = ImMetrics.startTimer();
        try {
            handle(ProtoOfflinePushEventMapper.parse(payload));
            ImMetrics.messageStageLatency(OpsConstants.STAGE_OFFLINE_PUSH, System.nanoTime() - startedAt);
        } catch (IOException exception) {
            // 毒消息标记为不可重试，跳过退避重试并直接转入 DLT。
            throw BatchMessageProcessingException.nonRetryable(
                    0, "Malformed offline push protobuf payload", exception);
        }
    }

    void handleBatch(List<OfflinePushEvent> events) {
        if (events == null || events.isEmpty()) {
            return;
        }
        // 批内按 (serverMsgId, userId) 去重，避免重复事件并发抢占同一 Redis 租约触发 IN_FLIGHT 误杀整批。
        List<IndexedPushEvent> dedupedEvents = deduplicateBatchEvents(events);
        // 仅对非节点投递失败触发的事件做在线路由复检；节点直推已确认不可达时保留离线补偿资格。
        Set<String> recheckUserIds = new LinkedHashSet<>();
        for (IndexedPushEvent item : dedupedEvents) {
            OfflinePushEvent event = item.event();
            if (event.getTriggerReason() != OfflinePushTriggerReason.NODE_DELIVERY_FAILED
                    && event.getUserId() != null && !event.getUserId().isBlank()) {
                recheckUserIds.add(event.getUserId());
            }
        }
        Map<String, List<RouteSnapshot>> batchRoutes = findUsersRoutes(recheckUserIds);

        List<IndexedPushEvent> toPush = new ArrayList<>(dedupedEvents.size());
        for (IndexedPushEvent item : dedupedEvents) {
            OfflinePushEvent event = item.event();
            boolean nodeFailureCompensation = event.getTriggerReason() == OfflinePushTriggerReason.NODE_DELIVERY_FAILED;
            if (!nodeFailureCompensation) {
                String userId = event.getUserId();
                List<RouteSnapshot> routes = null;
                if (userId != null && !userId.isBlank()) {
                    routes = batchRoutes != null
                            ? batchRoutes.get(userId)
                            : findUserRoutes(userId);
                }
                // 消费期间用户已重新上线则抑制离线推送，避免在线端重复提醒。
                if (routes != null && !routes.isEmpty()) {
                    ImMetrics.offlinePushOutcome("none", "online_suppressed");
                    continue;
                }
            }
            // 触发原因只服务于内部消费决策，不下发给厂商或客户端。
            event.setTriggerReason(null);
            toPush.add(item);
        }
        if (toPush.isEmpty()) {
            return;
        }
        if (offlinePushExecutor == null || toPush.size() == 1) {
            for (IndexedPushEvent item : toPush) {
                try {
                    dispatchPush(item.event());
                } catch (RuntimeException exception) {
                    throw new BatchMessageProcessingException(item.batchIndex(), exception.getMessage(), exception);
                }
            }
            return;
        }
        // 有界线程池并发派发整批离线推送，记录首个失败的原始批内下标以驱动队列确定性重试/DLT。
        List<CompletableFuture<RuntimeException>> futures = new ArrayList<>(toPush.size());
        for (IndexedPushEvent item : toPush) {
            try {
                futures.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        dispatchPush(item.event());
                        return null;
                    } catch (RuntimeException exception) {
                        return exception;
                    }
                }, offlinePushExecutor));
            } catch (java.util.concurrent.RejectedExecutionException rejected) {
                futures.add(CompletableFuture.completedFuture(rejected));
            }
        }
        RuntimeException firstFailure = null;
        int firstFailureIndex = -1;
        for (int i = 0; i < futures.size(); i++) {
            CompletableFuture<RuntimeException> future = futures.get(i);
            int batchIndex = toPush.get(i).batchIndex();
            try {
                RuntimeException failure = future.join();
                if (failure != null && firstFailure == null) {
                    firstFailure = failure;
                    firstFailureIndex = batchIndex;
                }
            } catch (CompletionException exception) {
                RuntimeException unwrapped = exception.getCause() instanceof RuntimeException runtime
                        ? runtime
                        : new IllegalStateException("Offline push batch task failed", exception.getCause());
                if (firstFailure == null) {
                    firstFailure = unwrapped;
                    firstFailureIndex = batchIndex;
                }
            }
        }
        if (firstFailure != null) {
            throw new BatchMessageProcessingException(firstFailureIndex, firstFailure.getMessage(), firstFailure);
        }
    }

    private List<IndexedPushEvent> deduplicateBatchEvents(List<OfflinePushEvent> events) {
        List<IndexedPushEvent> result = new ArrayList<>(events.size());
        Map<String, Integer> seenPositions = new LinkedHashMap<>(events.size());
        for (int i = 0; i < events.size(); i++) {
            OfflinePushEvent event = events.get(i);
            if (event == null) {
                continue;
            }
            String serverMsgId = event.getServerMsgId();
            String userId = event.getUserId();
            if (serverMsgId != null && !serverMsgId.isBlank() && userId != null && !userId.isBlank()) {
                String key = serverMsgId + '\0' + userId;
                Integer existingPos = seenPositions.get(key);
                if (existingPos != null) {
                    ImMetrics.offlinePushOutcome("none", "batch_dedup");
                    OfflinePushEvent existing = result.get(existingPos).event();
                    // 同批重复事件若存在节点投递失败补偿原因，保留高优先级补偿语义以免被在线路由复检误抑制。
                    if (existing.getTriggerReason() != OfflinePushTriggerReason.NODE_DELIVERY_FAILED
                            && event.getTriggerReason() == OfflinePushTriggerReason.NODE_DELIVERY_FAILED) {
                        existing.setTriggerReason(OfflinePushTriggerReason.NODE_DELIVERY_FAILED);
                    }
                    continue;
                }
                seenPositions.put(key, result.size());
            }
            result.add(new IndexedPushEvent(i, event));
        }
        return result;
    }

    private record IndexedPushEvent(int batchIndex, OfflinePushEvent event) {
    }

    void handle(OfflinePushEvent event) {
        boolean nodeFailureCompensation = event.getTriggerReason() == OfflinePushTriggerReason.NODE_DELIVERY_FAILED;
        if (!nodeFailureCompensation && !findUserRoutes(event.getUserId()).isEmpty()) {
            ImMetrics.offlinePushOutcome("none", "online_suppressed");
            return;
        }
        // 触发原因只服务于内部消费决策，不下发给厂商或客户端。
        event.setTriggerReason(null);
        dispatchPush(event);
    }

    private void dispatchPush(OfflinePushEvent event) {
        // 委派 MessagePushServiceImpl 串联租约抢占与 ownerToken 围栏、频控/抑制决策、多厂商分发及回执状态推进。
        PushResult result = messagePushService.pushOffline(event);
        if (result == null || result.isSuccess() || result.isSuppressed()) {
            return;
        }
        // TERMINAL_FAILED 实现 NonRetryableQueueFailure，由队列适配器跳过退避重试并直接转入 DLT。
        throw new OfflinePushDeliveryException(
                result.getOutcome(),
                "Offline push did not succeed: outcome=" + result.getOutcome().getCode()
                        + ", userId=" + event.getUserId()
                        + ", serverMsgId=" + event.getServerMsgId()
                        + ", reason=" + result.getTraceId());
    }

    private Map<String, List<RouteSnapshot>> findUsersRoutes(Set<String> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Map.of();
        }
        if (onlineRouteService != null) {
            return onlineRouteService.findByUsers(userIds);
        }
        return null;
    }

    private List<RouteSnapshot> findUserRoutes(String userId) {
        if (onlineRouteService != null) {
            return onlineRouteService.findByUser(userId);
        }
        if (onlineRouteQueryService != null) {
            return onlineRouteQueryService.findByUser(userId);
        }
        return List.of();
    }
}
