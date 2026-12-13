package com.cheeseocean.im.postbox.service.impl;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.api.enums.PushOutcomeType;
import com.cheeseocean.im.common.core.constants.MessageDisplayConstants;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.util.ConversationIdUtil;
import com.cheeseocean.im.postbox.entity.OfflinePushConfig;
import com.cheeseocean.im.postbox.entity.OfflinePushResult;
import com.cheeseocean.im.postbox.entity.PushMessage;
import com.cheeseocean.im.postbox.provider.PushProvider;
import com.cheeseocean.im.postbox.service.OfflinePushService;
import com.cheeseocean.im.postbox.state.PushStateStore;
import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 离线推送服务实现。
 *
 * <p>通过有界执行器向多厂商提供商派发离线推送，区分业务抑制、可重试失败、模糊超时结果与最终失败，
 * 并在推送载体中保留规范会话身份（s:/g:/n:/ng:）、{@code seq} 与群 ID。</p>
 *
 * @author xxxcrel
 */
@Service
public class OfflinePushServiceImpl implements OfflinePushService {

    private static final Logger logger = CommonLoggers.POSTBOX;

    private static final String OFFLINE_PUSH_CONFIG_KEY_PREFIX = "cheese_im:offline_push_config:";
    private static final String INTERNAL_ATTRIBUTE_PREFIX = "_cheeseim_";
    private static final long CACHE_EXPIRE_HOURS = 24;
    private static final int PHASE_PENDING = 0;
    private static final int PHASE_DISPATCHED = 1;
    private static final int PHASE_ABORTED = 2;

    private final List<PushProvider> pushProviders;
    private final DeviceTokenServiceImpl deviceTokenService;
    private final StringRedisTemplate redisTemplate;
    private final PushStateStore pushStateStore;
    private final Executor offlinePushExecutor;
    private final int submissionBatchSize;
    private final long submissionBatchTimeoutMillis;
    private final int maxConcurrencyPerVendor;
    private final long vendorPermitAcquireTimeoutMillis;
    private final ConcurrentHashMap<String, Semaphore> vendorBulkheads = new ConcurrentHashMap<>();

    @Autowired
    public OfflinePushServiceImpl(
            List<PushProvider> pushProviders,
            DeviceTokenServiceImpl deviceTokenService,
            StringRedisTemplate redisTemplate,
            PushStateStore pushStateStore,
            @Qualifier("offlinePushExecutor") Executor offlinePushExecutor,
            @Value("${cheeseim.push.executor.batch-size:500}") int submissionBatchSize,
            @Value("${cheeseim.push.executor.batch-timeout-ms:30000}") long submissionBatchTimeoutMillis,
            @Value("${cheeseim.push.executor.max-concurrency-per-vendor:16}") int maxConcurrencyPerVendor,
            @Value("${cheeseim.push.executor.vendor-permit-acquire-timeout-ms:200}") long vendorPermitAcquireTimeoutMillis) {
        this.pushProviders = pushProviders;
        this.deviceTokenService = deviceTokenService;
        this.redisTemplate = redisTemplate;
        this.pushStateStore = pushStateStore;
        this.offlinePushExecutor = offlinePushExecutor;
        this.submissionBatchSize = Math.max(1, submissionBatchSize);
        this.submissionBatchTimeoutMillis = Math.max(100L, submissionBatchTimeoutMillis);
        this.maxConcurrencyPerVendor = Math.max(1, maxConcurrencyPerVendor);
        this.vendorPermitAcquireTimeoutMillis = Math.max(1L, vendorPermitAcquireTimeoutMillis);
    }

    public OfflinePushServiceImpl(
            List<PushProvider> pushProviders,
            DeviceTokenServiceImpl deviceTokenService,
            StringRedisTemplate redisTemplate,
            PushStateStore pushStateStore,
            Executor offlinePushExecutor,
            int submissionBatchSize,
            long submissionBatchTimeoutMillis) {
        this(pushProviders, deviceTokenService, redisTemplate, pushStateStore,
                offlinePushExecutor, submissionBatchSize, submissionBatchTimeoutMillis, 16, 200L);
    }

    @Override
    public OfflinePushResult pushMessageToUsers(Message message, List<String> targetUsers) {
        return pushMessageToUsers(message, targetUsers, null);
    }

    private OfflinePushResult pushMessageToUsers(
            Message message,
            List<String> targetUsers,
            LateSettlementCallback lateSettlementCallback) {
        try {
            if (message == null || targetUsers == null || targetUsers.isEmpty()) {
                OfflinePushResult invalid = OfflinePushResult.failure("参数无效");
                if (targetUsers != null && targetUsers.size() == 1) {
                    invalid = OfflinePushResult.failure(targetUsers.get(0), PushOutcomeType.TERMINAL_FAILED, "参数无效");
                }
                return invalid;
            }

            long startTime = System.currentTimeMillis();

            logger.debug("开始离线推送: messageID={}, targetUsers={}",
                    message.getServerMsgId(), targetUsers.size());

            Map<String, UserPushOutcome> outcomes = new ConcurrentHashMap<>();

            // 分批提交并等待，限制在途 future 数量；线程池队列满时明确记录可重试过载失败。
            for (int batchStart = 0; batchStart < targetUsers.size(); batchStart += submissionBatchSize) {
                int batchEnd = Math.min(targetUsers.size(), batchStart + submissionBatchSize);
                Map<CompletableFuture<Void>, SubmittedTask> futures = new LinkedHashMap<>(batchEnd - batchStart);
                for (String userID : targetUsers.subList(batchStart, batchEnd)) {
                    AtomicInteger taskPhase = new AtomicInteger(PHASE_PENDING);
                    try {
                        CompletableFuture<Void> future = CompletableFuture.runAsync(() -> {
                            Map<String, String> userProviderResults = new HashMap<>();
                            try {
                                if (taskPhase.get() == PHASE_ABORTED) {
                                    return;
                                }
                                OfflinePushConfig config = getUserOfflinePushConfig(userID);
                                if (!config.isEnabled()) {
                                    ImMetrics.offlinePushOutcome("none", "suppressed");
                                    recordOutcome(outcomes, userID,
                                            UserPushOutcome.of(PushOutcomeType.SUPPRESSED, "用户已禁用离线推送", userProviderResults),
                                            lateSettlementCallback);
                                    return;
                                }

                                if (config.isInQuietTime() && !config.isAllowDuringQuietTime()) {
                                    ImMetrics.offlinePushOutcome("none", "suppressed");
                                    recordOutcome(outcomes, userID,
                                            UserPushOutcome.of(PushOutcomeType.SUPPRESSED, "当前在免打扰时间", userProviderResults),
                                            lateSettlementCallback);
                                    return;
                                }

                                String title = generatePushTitle(message);
                                String content = generatePushContent(message);
                                List<PushMessage> pushMessages = createPushMessagesForUser(
                                        userID, title, content, message);

                                if (pushMessages.isEmpty()) {
                                    ImMetrics.offlinePushOutcome("none", "suppressed");
                                    recordOutcome(outcomes, userID,
                                            UserPushOutcome.of(PushOutcomeType.SUPPRESSED, "无可用的推送消息", userProviderResults),
                                            lateSettlementCallback);
                                    return;
                                }

                                if (taskPhase.get() == PHASE_ABORTED) {
                                    return;
                                }

                                // 仅在显式配置每日配额上限（>0）时原子预占配额；默认 0 表示不限，节省 1~2 次 Redis Lua 往返。
                                int maxDailyCount = config.getMaxDailyCount() == null ? 0 : config.getMaxDailyCount();
                                boolean quotaClaimed = false;
                                if (maxDailyCount > 0) {
                                    if (!pushStateStore.claimDailyQuota(userID, maxDailyCount)) {
                                        ImMetrics.offlinePushOutcome("none", "suppressed");
                                        recordOutcome(outcomes, userID,
                                                UserPushOutcome.of(PushOutcomeType.SUPPRESSED, "已达到每日推送上限", userProviderResults),
                                                lateSettlementCallback);
                                        return;
                                    }
                                    quotaClaimed = true;
                                }

                                boolean userPushSuccess = false;
                                boolean anyAmbiguous = false;
                                boolean anyRetryable = false;
                                boolean abortedBeforeVendor = false;
                                StringBuilder userErrorBuilder = new StringBuilder();
                                try {
                                    for (PushMessage pushMessage : pushMessages) {
                                        PushProvider provider = selectPushProvider(
                                                pushMessage.getPlatformType(), pushMessage.getVendor());
                                        if (provider == null) {
                                            ImMetrics.offlinePushOutcome("none", "no_provider");
                                            userErrorBuilder.append("平台")
                                                    .append(pushMessage.getPlatformType().getDisplayName())
                                                    .append("无可用推送提供商; ");
                                            continue;
                                        }

                                        // 按厂商独立信号量做舱壁隔离，避免单个慢厂商拖垮其他厂商吞吐。
                                        Semaphore bulkhead = vendorBulkhead(provider.getProviderName());
                                        boolean acquired;
                                        try {
                                            acquired = bulkhead.tryAcquire(
                                                    vendorPermitAcquireTimeoutMillis, TimeUnit.MILLISECONDS);
                                        } catch (InterruptedException interrupted) {
                                            Thread.currentThread().interrupt();
                                            anyRetryable = true;
                                            userErrorBuilder.append(provider.getProviderName()).append(": 等待舱壁中断; ");
                                            break;
                                        }
                                        if (!acquired) {
                                            ImMetrics.offlinePushOutcome(provider.getProviderName(), "bulkhead_rejected");
                                            anyRetryable = true;
                                            userProviderResults.put(
                                                    userID + "_" + provider.getProviderName(), "厂商并发舱壁饱和");
                                            userErrorBuilder.append(provider.getProviderName()).append(": 厂商并发舱壁饱和; ");
                                            continue;
                                        }

                                        // 仅在尚未超时中止时进入厂商调用，避免队列积压超时后仍发往厂商。
                                        if (!enterVendorDispatch(taskPhase)) {
                                            bulkhead.release();
                                            abortedBeforeVendor = true;
                                            break;
                                        }

                                        long providerStarted = ImMetrics.startTimer();
                                        PushProvider.PushResult pushResult;
                                        try {
                                            pushResult = provider.sendPush(pushMessage);
                                            ImMetrics.offlinePush(provider.getProviderName(),
                                                    classifyVendorMetricResult(pushResult),
                                                    providerStarted);
                                        } catch (RuntimeException exception) {
                                            ImMetrics.offlinePush(provider.getProviderName(), "error", providerStarted);
                                            throw exception;
                                        } finally {
                                            bulkhead.release();
                                        }

                                        if (pushResult == null) {
                                            anyAmbiguous = true;
                                            userProviderResults.put(userID + "_" + provider.getProviderName(), "空响应");
                                            userErrorBuilder.append(provider.getProviderName()).append(": 空响应; ");
                                            continue;
                                        }

                                        userProviderResults.put(userID + "_" + provider.getProviderName(),
                                                pushResult.isSuccess() ? "成功" : pushResult.getErrorMessage());

                                        if (pushResult.isSuccess()) {
                                            userPushSuccess = true;
                                            break;
                                        }
                                        if (pushResult.isAmbiguous()) {
                                            anyAmbiguous = true;
                                        } else if (pushResult.isRetryable()) {
                                            anyRetryable = true;
                                        } else if (isInvalidTokenRejection(pushResult.getErrorMessage())) {
                                            // 厂商明确回报失效/卸载 Token 时立即摘除，避免后续持续无效投递。
                                            evictInvalidTokenSafely(userID, pushMessage.getPlatformID());
                                        }
                                        userErrorBuilder.append(provider.getProviderName())
                                                .append(": ").append(pushResult.getErrorMessage()).append("; ");
                                    }

                                    if (abortedBeforeVendor) {
                                        return;
                                    }
                                    if (userPushSuccess) {
                                        recordOutcome(outcomes, userID,
                                                UserPushOutcome.success(userProviderResults),
                                                lateSettlementCallback);
                                    } else {
                                        PushOutcomeType failureType = anyAmbiguous
                                                ? PushOutcomeType.AMBIGUOUS
                                                : (anyRetryable ? PushOutcomeType.RETRYABLE_FAILED : PushOutcomeType.TERMINAL_FAILED);
                                        recordOutcome(outcomes, userID,
                                                UserPushOutcome.of(failureType, userErrorBuilder.toString(), userProviderResults),
                                                lateSettlementCallback);
                                    }
                                } finally {
                                    if (quotaClaimed && !userPushSuccess) {
                                        pushStateStore.releaseDailyQuota(userID);
                                    }
                                }

                            } catch (Exception e) {
                                logger.error("用户离线推送异常: userID={}", userID, e);
                                PushOutcomeType outcomeType = taskPhase.get() == PHASE_DISPATCHED
                                        ? PushOutcomeType.AMBIGUOUS
                                        : PushOutcomeType.RETRYABLE_FAILED;
                                recordOutcome(outcomes, userID,
                                        UserPushOutcome.of(outcomeType, "推送异常: " + e.getMessage(), userProviderResults),
                                        lateSettlementCallback);
                            }
                        }, offlinePushExecutor);
                        futures.put(future, new SubmittedTask(userID, taskPhase));
                    } catch (RejectedExecutionException exception) {
                        ImMetrics.offlinePushOutcome("none", "rejected");
                        logger.warn("离线推送线程池过载，拒绝任务: userID={}", userID);
                        outcomes.putIfAbsent(userID,
                                UserPushOutcome.of(PushOutcomeType.RETRYABLE_FAILED, "离线推送服务繁忙", Map.of()));
                    }
                }
                awaitBatch(futures, outcomes);
            }

            long totalResponseTime = System.currentTimeMillis() - startTime;

            Map<String, UserPushOutcome> frozenOutcomes = Map.copyOf(outcomes);
            List<String> successUsers = frozenOutcomes.entrySet().stream()
                    .filter(entry -> entry.getValue().success())
                    .map(Map.Entry::getKey).toList();
            List<String> failedUsers = frozenOutcomes.entrySet().stream()
                    .filter(entry -> !entry.getValue().success())
                    .map(Map.Entry::getKey).toList();
            Map<String, String> userErrors = new HashMap<>();
            Map<String, PushOutcomeType> userOutcomes = new HashMap<>();
            Map<String, String> providerResults = new HashMap<>();
            frozenOutcomes.forEach((userId, outcome) -> {
                userOutcomes.put(userId, outcome.outcomeType());
                if (!outcome.success()) {
                    userErrors.put(userId, outcome.error());
                }
                providerResults.putAll(outcome.providerResults());
            });
            OfflinePushResult result;
            if (successUsers.isEmpty() && failedUsers.isEmpty()) {
                result = OfflinePushResult.failure("没有用户进行推送");
            } else if (failedUsers.isEmpty()) {
                result = OfflinePushResult.success(successUsers);
            } else {
                result = OfflinePushResult.partial(successUsers, failedUsers, userErrors);
            }

            result.setUserOutcomes(userOutcomes);
            result.setProviderResults(providerResults);
            result.setTotalResponseTime(totalResponseTime);

            logger.debug("离线推送完成: messageID={}, targetUsers={}, successCount={}, failedCount={}, totalTime={}ms",
                    message.getServerMsgId(), targetUsers.size(),
                    successUsers.size(), failedUsers.size(), totalResponseTime);

            return result;

        } catch (Exception e) {
            logger.error("离线推送异常: messageID={}, targetUsers={}",
                    message == null ? null : message.getServerMsgId(),
                    targetUsers == null ? 0 : targetUsers.size(), e);
            return OfflinePushResult.failure("离线推送异常: " + e.getMessage());
        }
    }

    private void recordOutcome(
            Map<String, UserPushOutcome> outcomes,
            String userId,
            UserPushOutcome outcome,
            LateSettlementCallback lateSettlementCallback) {
        boolean recordedFirst = outcomes.putIfAbsent(userId, outcome) == null;
        if (!recordedFirst && lateSettlementCallback != null) {
            lateSettlementCallback.onSettled(userId, outcome.outcomeType(), outcome.error());
        }
    }

    private boolean enterVendorDispatch(AtomicInteger taskPhase) {
        while (true) {
            int current = taskPhase.get();
            if (current == PHASE_ABORTED) {
                return false;
            }
            if (current == PHASE_DISPATCHED) {
                return true;
            }
            if (taskPhase.compareAndSet(PHASE_PENDING, PHASE_DISPATCHED)) {
                return true;
            }
        }
    }

    private void awaitBatch(
            Map<CompletableFuture<Void>, SubmittedTask> futures,
            Map<String, UserPushOutcome> outcomes) {
        if (futures.isEmpty()) {
            return;
        }
        try {
            CompletableFuture.allOf(futures.keySet().toArray(new CompletableFuture<?>[0]))
                    .get(submissionBatchTimeoutMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException exception) {
            long unfinished = futures.keySet().stream().filter(future -> !future.isDone()).count();
            futures.forEach((future, task) -> {
                if (!future.isDone()) {
                    boolean abortedBeforeVendor = task.taskPhase().compareAndSet(PHASE_PENDING, PHASE_ABORTED);
                    future.cancel(true);
                    PushOutcomeType timeoutOutcome = abortedBeforeVendor
                            ? PushOutcomeType.RETRYABLE_FAILED
                            : PushOutcomeType.AMBIGUOUS;
                    if (outcomes.putIfAbsent(task.userId(),
                            UserPushOutcome.of(timeoutOutcome, "离线推送执行超时", Map.of())) == null) {
                        ImMetrics.offlinePushOutcome("none", "timeout");
                    }
                }
            });
            logger.error("离线推送批次执行超时: timeoutMs={}, unfinished={}",
                    submissionBatchTimeoutMillis, unfinished);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待离线推送批次时被中断", exception);
        } catch (java.util.concurrent.ExecutionException exception) {
            throw new IllegalStateException("离线推送批次执行失败", exception.getCause());
        }
    }

    private static String classifyVendorMetricResult(PushProvider.PushResult pushResult) {
        if (pushResult == null || pushResult.isAmbiguous()) {
            return "ambiguous";
        }
        if (pushResult.isSuccess()) {
            return "success";
        }
        return pushResult.isRetryable() ? "retryable" : "terminal";
    }

    private record SubmittedTask(String userId, AtomicInteger taskPhase) {
    }

    private record UserPushOutcome(PushOutcomeType outcomeType, String error, Map<String, String> providerResults) {
        private UserPushOutcome {
            outcomeType = outcomeType == null ? PushOutcomeType.RETRYABLE_FAILED : outcomeType;
            providerResults = Map.copyOf(providerResults);
        }

        boolean success() {
            return outcomeType == PushOutcomeType.SUCCEEDED;
        }

        static UserPushOutcome success(Map<String, String> providerResults) {
            return new UserPushOutcome(PushOutcomeType.SUCCEEDED, null, providerResults);
        }

        static UserPushOutcome of(PushOutcomeType outcomeType, String error, Map<String, String> providerResults) {
            return new UserPushOutcome(outcomeType, error, providerResults);
        }
    }

    @Override
    public OfflinePushResult pushMessageToUser(Message message, String userID) {
        return pushMessageToUser(message, userID, null);
    }

    @Override
    public OfflinePushResult pushMessageToUser(
            Message message,
            String userID,
            LateSettlementCallback lateSettlementCallback) {
        List<String> targetUsers = new ArrayList<>();
        targetUsers.add(userID);
        return pushMessageToUsers(message, targetUsers, lateSettlementCallback);
    }

    @Override
    public boolean isOfflinePushEnabled(String userID) {
        try {
            OfflinePushConfig config = getUserOfflinePushConfig(userID);
            return config.isEnabled();
        } catch (Exception e) {
            logger.error("检查用户离线推送状态失败: userID={}", userID, e);
            return true;
        }
    }

    @Override
    public OfflinePushConfig getUserOfflinePushConfig(String userID) {
        try {
            String configKey = OFFLINE_PUSH_CONFIG_KEY_PREFIX + userID;
            Map<Object, Object> configMap = redisTemplate.opsForHash().entries(configKey);

            if (configMap != null && !configMap.isEmpty()) {
                return mapToOfflinePushConfig(configMap);
            }
            // 未显式定制配置的用户直接返回默认对象，不再把海量默认配置写回 Redis 引发写风暴与内存膨胀。
            return new OfflinePushConfig(userID);

        } catch (Exception e) {
            logger.error("获取用户离线推送配置失败: userID={}", userID, e);
            return new OfflinePushConfig(userID);
        }
    }

    private static boolean isInvalidTokenRejection(String errorMessage) {
        if (errorMessage == null || errorMessage.isBlank()) {
            return false;
        }
        return errorMessage.contains("BadDeviceToken")
                || errorMessage.contains("Unregistered")
                || errorMessage.contains("UNREGISTERED")
                || errorMessage.contains("DeviceTokenNotForTopic")
                || errorMessage.contains("80300007");
    }

    private void evictInvalidTokenSafely(String userID, Integer platformID) {
        if (platformID == null || platformID <= 0) {
            return;
        }
        try {
            deviceTokenService.removeDeviceToken(userID, platformID);
        } catch (RuntimeException ignored) {
            // 清理失效 Token 失败不影响本次主结果结算。
        }
    }

    private Semaphore vendorBulkhead(String providerName) {
        String key = providerName == null || providerName.isBlank()
                ? "default"
                : providerName.trim().toLowerCase(Locale.ROOT);
        return vendorBulkheads.computeIfAbsent(key, ignored -> new Semaphore(maxConcurrencyPerVendor));
    }

    private PushProvider selectPushProvider(PlatformType platformType, String vendor) {
        if (pushProviders == null || pushProviders.isEmpty()) {
            return null;
        }
        if (vendor != null && !vendor.isBlank()) {
            String targetVendor = vendor.trim();
            for (PushProvider provider : pushProviders) {
                if (provider.supportsPlatform(platformType)
                        && provider.isAvailable()
                        && targetVendor.equalsIgnoreCase(provider.getProviderName())) {
                    return provider;
                }
            }
        }
        for (PushProvider provider : pushProviders) {
            if (provider.supportsPlatform(platformType) && provider.isAvailable()) {
                return provider;
            }
        }
        return null;
    }

    private String generatePushTitle(Message message) {
        if (isNotificationMessage(message)) {
            return MessageDisplayConstants.PUSH_TITLE_SYSTEM_NOTIFICATION;
        }
        ChatType chatType = resolveChatType(message);
        if (chatType == ChatType.PRIVATE) {
            return message.getSenderNickName() != null
                    ? message.getSenderNickName()
                    : MessageDisplayConstants.PUSH_TITLE_NEW_MESSAGE;
        } else if (chatType == ChatType.GROUP) {
            return MessageDisplayConstants.PUSH_TITLE_GROUP_MESSAGE;
        } else {
            return MessageDisplayConstants.PUSH_TITLE_SYSTEM_NOTIFICATION;
        }
    }

    private String generatePushContent(Message message) {
        byte[] rawContent = message.getContent();
        String content = rawContent == null ? "" : new String(rawContent, StandardCharsets.UTF_8);
        if (content.isBlank()) {
            if (isNotificationMessage(message)) {
                return MessageDisplayConstants.PUSH_CONTENT_NEW_SYSTEM_NOTIFICATION;
            }
            ContentType contentType = message.getContentType();
            if (contentType != null) {
                switch (contentType) {
                    case IMAGE: return MessageDisplayConstants.PUSH_CONTENT_IMAGE;
                    case VOICE: return MessageDisplayConstants.PUSH_CONTENT_VOICE;
                    case VIDEO: return MessageDisplayConstants.PUSH_CONTENT_VIDEO;
                    case FILE: return MessageDisplayConstants.PUSH_CONTENT_FILE;
                    case LOCATION: return MessageDisplayConstants.PUSH_CONTENT_LOCATION;
                    default: return MessageDisplayConstants.PUSH_TITLE_NEW_MESSAGE;
                }
            }
            return MessageDisplayConstants.PUSH_TITLE_NEW_MESSAGE;
        }

        if (content.length() > 100) {
            return content.substring(0, 97) + "...";
        }

        return content;
    }

    private boolean isNotificationMessage(Message message) {
        if (message == null) {
            return false;
        }
        if (message.getChatType() == ChatType.NOTIFICATION) {
            return true;
        }
        if (ConversationIdUtil.isNotificationConversation(message.getConversationId())) {
            return true;
        }
        return message.getOptions() != null && Boolean.TRUE.equals(message.getOptions().getNotification());
    }

    private ChatType resolveChatType(Message message) {
        if (message == null) {
            return ChatType.PRIVATE;
        }
        if (message.getChatType() != null) {
            return message.getChatType();
        }
        ChatType inferred = ConversationIdUtil.inferChatType(message.getConversationId());
        return inferred != null ? inferred : ChatType.PRIVATE;
    }

    private List<PushMessage> createPushMessagesForUser(String userID, String title, String content, Message originalMessage) {
        List<PushMessage> pushMessages = new ArrayList<>();
        List<DeviceTokenServiceImpl.DeviceTokenEntry> entries = deviceTokenService.getUserDeviceTokenEntries(userID);
        if (entries != null && !entries.isEmpty()) {
            for (DeviceTokenServiceImpl.DeviceTokenEntry entry : entries) {
                PushMessage pushMessage = createPushMessageForPlatform(
                        userID, entry.platformId(), title, content, originalMessage);
                if (pushMessage != null) {
                    pushMessage.setDeviceToken(entry.deviceToken());
                    pushMessage.setVendor(entry.vendor());
                    pushMessages.add(pushMessage);
                }
            }
            return pushMessages;
        }
        Map<Integer, String> tokens = deviceTokenService.getUserDeviceTokens(userID);
        if (tokens == null || tokens.isEmpty()) {
            return pushMessages;
        }
        tokens.forEach((platformId, token) -> {
            PushMessage pushMessage = createPushMessageForPlatform(userID, platformId, title, content, originalMessage);
            if (pushMessage != null) {
                pushMessage.setDeviceToken(token);
                pushMessages.add(pushMessage);
            }
        });
        return pushMessages;
    }

    PushMessage createPushMessageForPlatform(String userID, Integer platformID, String title, String content, Message originalMessage) {
        try {
            PushMessage pushMessage = new PushMessage(userID, title, content);
            pushMessage.setPlatformID(platformID);

            if (originalMessage != null) {
                ChatType chatType = resolveChatType(originalMessage);
                ContentType contentType = originalMessage.getContentType();
                String canonicalConversationId = ConversationIdUtil.resolveCanonicalConversationId(originalMessage, userID);
                String groupId = (originalMessage.getGroupId() != null && !originalMessage.getGroupId().isBlank())
                        ? originalMessage.getGroupId()
                        : ConversationIdUtil.extractGroupId(canonicalConversationId);

                pushMessage.setMessageID(originalMessage.getServerMsgId());
                pushMessage.setSenderID(originalMessage.getSenderId());
                pushMessage.setSenderNickname(originalMessage.getSenderNickName());
                pushMessage.setMessageType(contentType == null ? ContentType.TEXT.getCode() : contentType.getCode());
                pushMessage.setConversationType(chatType.getCode());
                pushMessage.setConversationID(canonicalConversationId);
                pushMessage.setGroupID(groupId);
                pushMessage.setSeq(originalMessage.getSeq());

                Map<String, Object> extraData = new HashMap<>();
                if (originalMessage.getAttributes() != null && !originalMessage.getAttributes().isEmpty()) {
                    for (Map.Entry<String, String> entry : originalMessage.getAttributes().entrySet()) {
                        String key = entry.getKey();
                        String value = entry.getValue();
                        if (key != null && value != null && !key.startsWith(INTERNAL_ATTRIBUTE_PREFIX)) {
                            extraData.put(key, value);
                        }
                    }
                }
                if (originalMessage.getUniqueId() != null) {
                    extraData.put("uniqueID", originalMessage.getUniqueId());
                }
                if (isNotificationMessage(originalMessage)) {
                    extraData.put("notification", true);
                }
                pushMessage.setExtras(extraData);
            }

            configurePlatformSpecificProperties(pushMessage, platformID);
            return pushMessage;
        } catch (Exception e) {
            logger.error("创建平台推送消息失败: userID={}, platformID={}", userID, platformID, e);
            return null;
        }
    }

    private void configurePlatformSpecificProperties(PushMessage pushMessage, Integer platformID) {
        switch (PlatformType.fromCode(platformID)) {
            case IOS:
                pushMessage.setSound("default");
                pushMessage.setBadge(1);
                pushMessage.setCategory("MESSAGE");
                break;
            case ANDROID:
                pushMessage.setSound("default");
                pushMessage.setPriority(2);
                break;
            default:
                pushMessage.setPriority(2);
                break;
        }
    }

    private OfflinePushConfig mapToOfflinePushConfig(Map<Object, Object> map) {
        OfflinePushConfig config = new OfflinePushConfig();
        config.setUserID((String) map.get("userID"));

        Object enabled = map.get("enabled");
        if (enabled != null) {
            config.setEnabled(Boolean.parseBoolean(enabled.toString()));
        }

        Object maxDailyCount = map.get("maxDailyCount");
        if (maxDailyCount != null) {
            config.setMaxDailyCount(Integer.parseInt(maxDailyCount.toString()));
        }

        Object currentDailyCount = map.get("currentDailyCount");
        if (currentDailyCount != null) {
            config.setCurrentDailyCount(Integer.parseInt(currentDailyCount.toString()));
        }

        config.setQuietStartTime((String) map.get("quietStartTime"));
        config.setQuietEndTime((String) map.get("quietEndTime"));

        Object allowDuringQuietTime = map.get("allowDuringQuietTime");
        if (allowDuringQuietTime != null) {
            config.setAllowDuringQuietTime(Boolean.parseBoolean(allowDuringQuietTime.toString()));
        }

        Object lastUpdateTime = map.get("lastUpdateTime");
        if (lastUpdateTime != null) {
            config.setLastUpdateTime(Long.parseLong(lastUpdateTime.toString()));
        }

        return config;
    }

    private Map<String, String> offlinePushConfigToMap(OfflinePushConfig config) {
        Map<String, String> map = new HashMap<>();
        map.put("userID", config.getUserID());
        map.put("enabled", String.valueOf(config.isEnabled()));
        map.put("maxDailyCount", String.valueOf(config.getMaxDailyCount()));
        map.put("quietStartTime", config.getQuietStartTime());
        map.put("quietEndTime", config.getQuietEndTime());
        map.put("allowDuringQuietTime", String.valueOf(config.isAllowDuringQuietTime()));
        map.put("lastUpdateTime", String.valueOf(config.getLastUpdateTime()));
        return map;
    }
}
