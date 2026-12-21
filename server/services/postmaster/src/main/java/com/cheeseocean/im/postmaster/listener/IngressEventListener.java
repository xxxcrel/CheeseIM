package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dto.conversation.EnsureSingleConversationRequest;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.enums.MessageSource;
import com.cheeseocean.im.common.api.enums.MessageStatus;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.api.event.GroupFanoutEvent;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionDecision;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionResult;
import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.history.HistoryCommitInput;
import com.cheeseocean.im.common.core.history.HistoryCommitResult;
import com.cheeseocean.im.common.core.history.HistoryIdentityConflictException;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import com.cheeseocean.im.common.core.queue.BatchMessageProcessingException;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.annotation.QueueListener;
import com.cheeseocean.im.common.core.send.MessageSendFingerprint;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.store.idempotency.ingress.IngressMessageInboxStore;
import com.cheeseocean.im.common.core.util.ConversationIdUtil;
import com.cheeseocean.im.common.core.util.IdGenerator;
import com.cheeseocean.im.postmaster.sender.MessageProducer;
import com.cheeseocean.im.postmaster.service.GroupFanoutPlanner;
import com.cheeseocean.im.postmaster.service.GroupMembershipFacade;
import com.cheeseocean.im.postmaster.service.MessagePolicyEngine;
import com.cheeseocean.im.postmaster.service.MessageRouteDecision;
import com.cheeseocean.im.postmaster.service.SuperGroupSeqNudgeService;
import com.cheeseocean.im.postmaster.service.UserMaxSeqPersistenceWriter;
import org.apache.dubbo.config.annotation.DubboReference;
import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.IntFunction;

/**
 * {@code INGRESS} 队列批量消费者，负责群权限聚合、历史库事务内原子定序落盘与投递事件编排。
 *
 * @author xxxcrel
 */
@Component
public class IngressEventListener {

    private static final Logger log = CommonLoggers.POSTMASTER;
    private static final long MAX_INBOX_LEASE_WAIT_MS = 5_000L;

    private final MessageProducer messageProducer;
    private final GroupMembershipFacade groupMembershipFacade;
    private final MessagePolicyEngine messagePolicyEngine;
    private final GroupFanoutPlanner groupFanoutPlanner;
    private final ConversationStateStore conversationStateStore;
    private final UserMaxSeqPersistenceWriter userMaxSeqPersistenceWriter;
    private final IngressMessageInboxStore ingressMessageInboxStore;
    private final MessageHistoryRepository messageHistoryRepository;
    private final SuperGroupSeqNudgeService superGroupSeqNudgeService;
    private final boolean crossConversationBatchEnabled;
    @DubboReference(check = false, retries = 0)
    private ConversationService conversationService;

    /**
     * Spring 主注入构造器。
     */
    @Autowired
    public IngressEventListener(
            MessageProducer messageProducer,
            GroupMembershipFacade groupMembershipFacade,
            MessagePolicyEngine messagePolicyEngine,
            GroupFanoutPlanner groupFanoutPlanner,
            ConversationStateStore conversationStateStore,
            UserMaxSeqPersistenceWriter userMaxSeqPersistenceWriter,
            IngressMessageInboxStore ingressMessageInboxStore,
            MessageHistoryRepository messageHistoryRepository,
            ObjectProvider<SuperGroupSeqNudgeService> superGroupSeqNudgeServiceProvider,
            @Value("${cheeseim.postmaster.ingress.cross-conversation-batch-enabled:true}")
            boolean crossConversationBatchEnabled) {
        this(
                messageProducer,
                groupMembershipFacade,
                messagePolicyEngine,
                groupFanoutPlanner,
                conversationStateStore,
                userMaxSeqPersistenceWriter,
                ingressMessageInboxStore,
                messageHistoryRepository,
                superGroupSeqNudgeServiceProvider == null ? null : superGroupSeqNudgeServiceProvider.getIfAvailable(),
                crossConversationBatchEnabled);
    }

    /**
     * 测试与显式装配构造器，允许指定是否启用跨会话合批处理。
     */
    public IngressEventListener(
            MessageProducer messageProducer,
            GroupMembershipFacade groupMembershipFacade,
            MessagePolicyEngine messagePolicyEngine,
            GroupFanoutPlanner groupFanoutPlanner,
            ConversationStateStore conversationStateStore,
            UserMaxSeqPersistenceWriter userMaxSeqPersistenceWriter,
            IngressMessageInboxStore ingressMessageInboxStore,
            MessageHistoryRepository messageHistoryRepository,
            boolean crossConversationBatchEnabled) {
        this(
                messageProducer,
                groupMembershipFacade,
                messagePolicyEngine,
                groupFanoutPlanner,
                conversationStateStore,
                userMaxSeqPersistenceWriter,
                ingressMessageInboxStore,
                messageHistoryRepository,
                (SuperGroupSeqNudgeService) null,
                crossConversationBatchEnabled);
    }

    /**
     * 测试便捷构造器，默认按逐运行段执行。
     */
    public IngressEventListener(
            MessageProducer messageProducer,
            GroupMembershipFacade groupMembershipFacade,
            MessagePolicyEngine messagePolicyEngine,
            GroupFanoutPlanner groupFanoutPlanner,
            ConversationStateStore conversationStateStore,
            UserMaxSeqPersistenceWriter userMaxSeqPersistenceWriter,
            IngressMessageInboxStore ingressMessageInboxStore,
            MessageHistoryRepository messageHistoryRepository) {
        this(
                messageProducer,
                groupMembershipFacade,
                messagePolicyEngine,
                groupFanoutPlanner,
                conversationStateStore,
                userMaxSeqPersistenceWriter,
                ingressMessageInboxStore,
                messageHistoryRepository,
                false);
    }

    private IngressEventListener(
            MessageProducer messageProducer,
            GroupMembershipFacade groupMembershipFacade,
            MessagePolicyEngine messagePolicyEngine,
            GroupFanoutPlanner groupFanoutPlanner,
            ConversationStateStore conversationStateStore,
            UserMaxSeqPersistenceWriter userMaxSeqPersistenceWriter,
            IngressMessageInboxStore ingressMessageInboxStore,
            MessageHistoryRepository messageHistoryRepository,
            SuperGroupSeqNudgeService superGroupSeqNudgeService,
            boolean crossConversationBatchEnabled) {
        this.messageProducer = messageProducer;
        this.groupMembershipFacade = groupMembershipFacade;
        this.messagePolicyEngine = messagePolicyEngine;
        this.groupFanoutPlanner = groupFanoutPlanner;
        this.conversationStateStore = conversationStateStore;
        this.userMaxSeqPersistenceWriter = userMaxSeqPersistenceWriter;
        this.ingressMessageInboxStore = ingressMessageInboxStore;
        this.messageHistoryRepository = messageHistoryRepository;
        this.superGroupSeqNudgeService = superGroupSeqNudgeService;
        this.crossConversationBatchEnabled = crossConversationBatchEnabled;
    }

    // 包级可见，供测试注入 ConversationService（生产路径由 @DubboReference 注入字段）。
    IngressEventListener(
            MessageProducer messageProducer,
            GroupMembershipFacade groupMembershipFacade,
            MessagePolicyEngine messagePolicyEngine,
            GroupFanoutPlanner groupFanoutPlanner,
            IngressMessageInboxStore ingressMessageInboxStore,
            MessageHistoryRepository messageHistoryRepository,
            ConversationService conversationService) {
        this(
                messageProducer,
                groupMembershipFacade,
                messagePolicyEngine,
                groupFanoutPlanner,
                null,
                null,
                ingressMessageInboxStore,
                messageHistoryRepository,
                false);
        this.conversationService = conversationService;
    }

    /**
     * 消费 {@code INGRESS} 批次，按规范会话身份分流并在历史库本地事务内完成定序与持久化。
     */
    // 队列 key 只保证分区顺序，不能代表批次内每条消息的领域会话身份；
    // 内部已按 canonical 会话分组并批量 claim inbox，设为 groupByKey=false 避免框架把整批拆碎成单条调用。
    @QueueListener(topic = TopicNames.INGRESS, group = "postmaster-ingress", concurrency = 1, batch = true, batchSize = 500, batchIntervalMs = 5, groupByKey = false)
    public void onMessage(List<Message> msgs) {
        long started = ImMetrics.startTimer();
        try {
            handle(msgs);
            ImMetrics.ingressBatch(true, msgs == null ? 0 : msgs.size(), started);
        } catch (RuntimeException exception) {
            ImMetrics.ingressBatch(false, msgs == null ? 0 : msgs.size(), started);
            throw exception;
        }
    }

    // 包级可见，供测试直接调用。
    // 同一个 queue key 可能包含单聊、不同接收方的通知及群通知，需逐条计算 canonical 身份；
    // 全程携带入口原始位置，确保前序全部完成或确认跳过后，才对外抛出确定性失败下标。
    void handle(List<Message> msgs) {
        if (msgs == null || msgs.isEmpty()) {
            return;
        }

        List<IndexedMessage> accepted = new ArrayList<>(msgs.size());
        for (int i = 0; i < msgs.size(); i++) {
            Message msg = msgs.get(i);
            if (msg == null) {
                continue;
            }
            accepted.add(new IndexedMessage(i, msg));
        }
        if (accepted.isEmpty()) {
            return;
        }
        long ingressNowMs = System.currentTimeMillis();
        for (IndexedMessage item : accepted) {
            Message msg = item.message();
            long originTs = msg.getGatewayRecvAtMs() > 0L
                    ? msg.getGatewayRecvAtMs()
                    : (msg.getCreateTime() == null ? 0L : msg.getCreateTime());
            if (originTs > 0L) {
                ImMetrics.messageStageDeltaMs(OpsConstants.STAGE_INGRESS_QUEUE_WAIT, ingressNowMs - originTs);
            }
        }

        PreparedBatch prepared = prepareUniqueBatch(accepted);
        if (prepared.uniqueEntries().isEmpty()) {
            if (prepared.earliestFailure() != null) {
                throw prepared.earliestFailure().toException();
            }
            return;
        }

        String ownerToken = IdGenerator.generateUUID();
        ClaimOutcome claimOutcome = acquireClaims(
                prepared.uniqueEntries(), ownerToken, prepared.earliestFailure());
        DeterministicFailure earliestFailure = claimOutcome.earliestFailure();
        List<ClaimedIngressEntry> processingEntries = claimOutcome.acquiredEntries();
        if (processingEntries.isEmpty()) {
            if (earliestFailure != null) {
                throw earliestFailure.toException();
            }
            return;
        }

        Set<String> pendingKeys = new LinkedHashSet<>(processingEntries.size());
        for (ClaimedIngressEntry entry : processingEntries) {
            pendingKeys.add(entry.inboxKey());
        }
        try {
            GroupPermissionOutcome permissionOutcome = validateGroupSendPermissions(processingEntries);
            if (permissionOutcome.earliestFailure() != null) {
                earliestFailure = earlierFailure(earliestFailure, permissionOutcome.earliestFailure());
                processingEntries = trimEntriesBeforeCutoffAndReleaseSuffix(
                        processingEntries, earliestFailure.originalIndex(), pendingKeys, ownerToken);
            }
            if (!processingEntries.isEmpty()) {
                long orchestrateStart = ImMetrics.startTimer();
                handleClaimed(
                        processingEntries,
                        permissionOutcome.permissions(),
                        permissionOutcome.replayOnlyInboxKeys(),
                        ownerToken,
                        pendingKeys);
                ImMetrics.messageStageLatency(
                        OpsConstants.STAGE_POSTMASTER_ORCHESTRATE, System.nanoTime() - orchestrateStart);
            }
        } catch (RuntimeException exception) {
            releaseLeasesQuietly(pendingKeys, ownerToken, exception);
            throw exception;
        }
        if (earliestFailure != null) {
            throw earliestFailure.toException();
        }
    }

    /**
     * 按最早确定性失败的原始批次下标截断当前批次：仅保留严格早于 {@code cutoffOriginalIndex}
     * 的健康前缀继续执行，并统一释放截断位置及之后的已获收件箱租约。
     */
    private List<ClaimedIngressEntry> trimEntriesBeforeCutoffAndReleaseSuffix(
            List<ClaimedIngressEntry> entries,
            int cutoffOriginalIndex,
            Set<String> pendingKeys,
            String ownerToken) {
        List<ClaimedIngressEntry> prefixEntries = new ArrayList<>(entries.size());
        List<String> suffixKeys = new ArrayList<>();
        for (ClaimedIngressEntry entry : entries) {
            if (entry.firstOriginalIndex() < cutoffOriginalIndex) {
                prefixEntries.add(entry);
            } else {
                suffixKeys.add(entry.inboxKey());
            }
        }
        if (!suffixKeys.isEmpty()) {
            suffixKeys.forEach(pendingKeys::remove);
            ingressMessageInboxStore.releaseBatch(suffixKeys, ownerToken);
        }
        return prefixEntries;
    }

    private void releaseLeasesQuietly(
            Collection<String> keys,
            String ownerToken,
            RuntimeException primaryException) {
        if (keys == null || keys.isEmpty()) {
            return;
        }
        try {
            ingressMessageInboxStore.releaseBatch(new ArrayList<>(keys), ownerToken);
        } catch (RuntimeException releaseFailure) {
            if (releaseFailure != primaryException) {
                primaryException.addSuppressed(releaseFailure);
            }
        }
    }

    private void handleClaimed(
            List<ClaimedIngressEntry> processingEntries,
            Map<String, GroupMessageSendPermissionResult> groupPermissions,
            Set<String> replayOnlyInboxKeys,
            String ownerToken,
            Set<String> pendingKeys) {
        Map<String, List<List<EventCtx>>> groups = new LinkedHashMap<>();
        for (ClaimedIngressEntry entry : processingEntries) {
            Message msg = entry.message();
            MessageRouteDecision decision = entry.decision();
            String convId = entry.conversationId();
            // PRIVATE + notification flag 与纯 NOTIFICATION 即使同属 n:，也不能互相决定创建/状态语义。
            ExecutionKey executionKey = new ExecutionKey(convId, msg.getChatType(), decision.notification());
            List<List<EventCtx>> runs = groups.computeIfAbsent(convId, ignored -> new ArrayList<>());
            List<EventCtx> lastRun = runs.isEmpty() ? null : runs.get(runs.size() - 1);
            // 同 canonical 下只合并连续相同语义，避免 A/B/A 语义交错被重排为 A/A/B。
            if (lastRun == null || !executionKey.equals(executionKey(lastRun.get(0)))) {
                lastRun = new ArrayList<>();
                runs.add(lastRun);
            }
            boolean replayOnly = replayOnlyInboxKeys != null && replayOnlyInboxKeys.contains(entry.inboxKey());
            lastRun.add(new EventCtx(
                    msg,
                    convId,
                    decision,
                    entry.inboxKey(),
                    entry.firstOriginalIndex(),
                    entry.payloadFingerprint(),
                    replayOnly));
        }
        List<List<EventCtx>> runs = groups.values().stream().flatMap(List::stream).toList();
        if (crossConversationBatchEnabled && runs.size() > 1) {
            handleRuns(runs, groupPermissions, ownerToken, pendingKeys);
            return;
        }
        executeSequentialRuns(runs, groupPermissions, ownerToken, pendingKeys);
    }

    private void executeSequentialRuns(
            List<List<EventCtx>> runs,
            Map<String, GroupMessageSendPermissionResult> groupPermissions,
            String ownerToken,
            Set<String> pendingKeys) {
        for (int i = 0; i < runs.size(); i++) {
            List<EventCtx> group = runs.get(i);
            try {
                handleRuns(List.of(group), groupPermissions, ownerToken, pendingKeys);
            } catch (BatchMessageProcessingException conflictEx) {
                int conflictIndex = conflictEx.getFailedIndex();
                List<List<EventCtx>> earlierRemaining = new ArrayList<>();
                for (int j = i + 1; j < runs.size(); j++) {
                    List<EventCtx> prefix = new ArrayList<>();
                    for (EventCtx ctx : runs.get(j)) {
                        if (ctx.originalIndex() < conflictIndex) {
                            prefix.add(ctx);
                        }
                    }
                    if (!prefix.isEmpty()) {
                        earlierRemaining.add(prefix);
                    }
                }
                if (!earlierRemaining.isEmpty()) {
                    executeSequentialRuns(earlierRemaining, groupPermissions, ownerToken, pendingKeys);
                }
                throw conflictEx;
            }
        }
    }

    private void handleRuns(
            List<List<EventCtx>> runs,
            Map<String, GroupMessageSendPermissionResult> groupPermissions,
            String ownerToken,
            Set<String> pendingKeys) {
        List<RunBatch> batches = new ArrayList<>(runs.size());
        for (List<EventCtx> group : runs) {
            List<EventCtx> storageMsgList = new ArrayList<>();
            List<EventCtx> storageNotificationList = new ArrayList<>();
            List<EventCtx> transientList = new ArrayList<>();
            for (EventCtx ctx : group) {
                if (!ctx.decision().persistHistory()) {
                    transientList.add(ctx);
                } else if (ctx.decision().notification()) {
                    storageNotificationList.add(ctx);
                } else {
                    storageMsgList.add(ctx);
                }
            }
            batches.add(new RunBatch(group, storageMsgList, storageNotificationList, transientList));
        }
        processRunBatches(batches, groupPermissions, ownerToken, pendingKeys);
    }

    /**
     * 统一提交与投递管线：
     * <ol>
     *   <li>在历史存储本地事务内原子完成 seq 分配、消息槽位与映射落库，并恢复重放快照与原始群版本；</li>
     *   <li>遇到 {@link HistoryIdentityConflictException} 时整批已回滚，先完成严格早于冲突原始下标的健康前缀，再精准抛出冲突下标；</li>
     *   <li>已撤回/已过期重放跳过视图创建、未读递增与投递，但仍包含在 {@code completeBatch} 中正常收口；</li>
     *   <li>先维护会话视图，再推进热水位（按 maxSeq 与对应群版本成对推进），最后按 {@code (groupId, convId, membershipVersion)} 拆分群扩散任务并在取得发布 ACK 后完成 inbox。</li>
     * </ol>
     */
    private void processRunBatches(
            List<RunBatch> batches,
            Map<String, GroupMessageSendPermissionResult> groupPermissions,
            String ownerToken,
            Set<String> pendingKeys) {
        List<EventCtx> orderedPersistent = new ArrayList<>();
        for (RunBatch batch : batches) {
            orderedPersistent.addAll(batch.storageMsgList);
            orderedPersistent.addAll(batch.storageNotificationList);
        }
        orderedPersistent.sort(Comparator.comparingInt(EventCtx::originalIndex));

        Set<Integer> suppressedOriginalIndices = Set.of();
        if (!orderedPersistent.isEmpty()) {
            if (messageHistoryRepository == null) {
                throw new IllegalStateException("MessageHistoryRepository is not configured");
            }
            List<HistoryCommitInput> commitInputs = new ArrayList<>(orderedPersistent.size());
            for (EventCtx ctx : orderedPersistent) {
                Message msg = ctx.msg();
                msg.setConversationId(ctx.convId());
                if (isBlank(msg.getServerMsgId())) {
                    msg.setServerMsgId(MessageSendFingerprint.deterministicServerMsgId(
                            msg.getSenderId(), ctx.convId(), msg.getClientMsgId()));
                }
                long candidateMembershipVersion = 0L;
                if (msg.getChatType() == ChatType.GROUP && !ctx.replayOnly()) {
                    GroupMessageSendPermissionResult permission =
                            requireGroupPermission(groupPermissions, msg.getGroupId());
                    candidateMembershipVersion = Math.max(0L, permission.getMembershipVersion());
                }
                commitInputs.add(new HistoryCommitInput(
                        ctx.originalIndex(),
                        ctx.convId(),
                        ctx.payloadFingerprint(),
                        msg,
                        candidateMembershipVersion,
                        ctx.replayOnly()));
            }

            long commitStart = ImMetrics.startTimer();
            List<HistoryCommitResult> commitResults;
            try {
                commitResults = messageHistoryRepository.commitBatch(commitInputs);
            } catch (HistoryIdentityConflictException conflictEx) {
                int conflictOriginalIndex = conflictEx.getOriginalIndex() >= 0
                        ? conflictEx.getOriginalIndex()
                        : commitInputs.get(0).originalIndex();
                List<RunBatch> prefixBatches = filterBatchesBeforeIndex(batches, conflictOriginalIndex);
                if (!prefixBatches.isEmpty()) {
                    processRunBatches(prefixBatches, groupPermissions, ownerToken, pendingKeys);
                }
                releaseSuffixKeys(batches, conflictOriginalIndex, pendingKeys, ownerToken);
                throw BatchMessageProcessingException.nonRetryable(
                        conflictOriginalIndex, conflictEx.getMessage(), conflictEx);
            }
            ImMetrics.messageStageLatency(OpsConstants.STAGE_HISTORY_PERSIST, System.nanoTime() - commitStart);

            if (commitResults == null || commitResults.size() != commitInputs.size()) {
                throw new IllegalStateException("MessageHistoryRepository.commitBatch returned incomplete results");
            }
            Map<Integer, HistoryCommitResult> resultsByOriginalIndex = new HashMap<>(commitResults.size());
            for (HistoryCommitResult result : commitResults) {
                if (result != null) {
                    resultsByOriginalIndex.put(result.originalIndex(), result);
                }
            }
            Set<Integer> suppressed = new HashSet<>();
            for (int i = 0; i < orderedPersistent.size(); i++) {
                EventCtx ctx = orderedPersistent.get(i);
                HistoryCommitResult result = resultsByOriginalIndex.get(ctx.originalIndex());
                if (result == null) {
                    result = commitResults.get(i);
                }
                if (result == null || result.originalIndex() != ctx.originalIndex()) {
                    throw new IllegalStateException(
                            "MessageHistoryRepository.commitBatch result misaligned at originalIndex="
                                    + ctx.originalIndex());
                }
                if (ctx.replayOnly() && result.isNewlyCommitted()) {
                    throw new IllegalStateException(
                            "Unauthorized group replay candidate unexpectedly committed as NEWLY_COMMITTED: originalIndex="
                                    + ctx.originalIndex());
                }
                applyCommitResult(ctx.msg(), result);
                if (result.isRevoked() || result.isExpired()) {
                    suppressed.add(ctx.originalIndex());
                }
            }
            suppressedOriginalIndices = suppressed;
        }

        List<RunBatch> activeBatches = new ArrayList<>(batches.size());
        for (RunBatch batch : batches) {
            List<EventCtx> activeMsgs = filterAndSortActive(batch.storageMsgList, suppressedOriginalIndices);
            List<EventCtx> activeNotifications = filterAndSortActive(
                    batch.storageNotificationList, suppressedOriginalIndices);
            RunBatch activeBatch = new RunBatch(batch.group, activeMsgs, activeNotifications, batch.transientList);
            if (!activeMsgs.isEmpty()) {
                activeBatch.seqBatch = computeSeqRange(activeMsgs);
            }
            if (!activeNotifications.isEmpty()) {
                activeBatch.notificationSeqBatch = computeSeqRange(activeNotifications);
            }
            activeBatches.add(activeBatch);
        }

        // Stage 4a: 会话视图维护（严格位于历史提交之后、热水位暴露与投递之前）
        Map<String, String> viewReadyTokens = ensureConversationsIfNeeded(activeBatches, groupPermissions);

        // Stage 4b: 推进用户与会话热水位（群会话将 maxSeq 与该条消息自身的 membershipVersion 成对推进）
        List<ConversationStateStore.UserMaxSeqAdvance> userAdvances = new ArrayList<>();
        Map<UserConvKey, PendingUserAdvance> mergedUserAdvances = new LinkedHashMap<>();
        Map<String, ConversationStateStore.PublishedProgress> convPublished = new LinkedHashMap<>();
        boolean hasVersionedGroupPublish = false;
        for (RunBatch batch : activeBatches) {
            if (batch.storageMsgList.isEmpty() || batch.seqBatch == null) {
                continue;
            }
            long currentMaxSeq = batch.seqBatch.endSeq();
            collectDirectUserState(batch.storageMsgList, batch.seqBatch.beginSeq(), currentMaxSeq, mergedUserAdvances);
            for (EventCtx ctx : batch.storageMsgList) {
                Message msg = ctx.msg();
                if (msg == null || msg.getSeq() == null || msg.getSeq() <= 0L) {
                    continue;
                }
                long membershipVersion = msg.getChatType() == ChatType.GROUP
                        ? Math.max(0L, msg.getMembershipVersion())
                        : 0L;
                if (membershipVersion > 0L) {
                    hasVersionedGroupPublish = true;
                }
                ConversationStateStore.PublishedProgress candidate =
                        new ConversationStateStore.PublishedProgress(msg.getSeq(), membershipVersion);
                convPublished.merge(ctx.convId(), candidate, (left, right) -> {
                    if (right.seq() > left.seq()) {
                        return right;
                    }
                    if (right.seq() == left.seq() && right.membershipVersion() > left.membershipVersion()) {
                        return right;
                    }
                    return left;
                });
            }
        }
        if (conversationStateStore != null && userMaxSeqPersistenceWriter != null && !mergedUserAdvances.isEmpty()) {
            for (Map.Entry<UserConvKey, PendingUserAdvance> entry : mergedUserAdvances.entrySet()) {
                UserConvKey key = entry.getKey();
                PendingUserAdvance pending = entry.getValue();
                List<Long> sortedUnread = pending.unreadSeqs.stream().distinct().sorted().toList();
                userAdvances.add(new ConversationStateStore.UserMaxSeqAdvance(
                        key.userId(),
                        key.conversationId(),
                        pending.maxSeq,
                        pending.minBatchSeq,
                        sortedUnread));
            }
            if (activeBatches.size() == 1) {
                for (ConversationStateStore.UserMaxSeqAdvance advance : userAdvances) {
                    conversationStateStore.advanceUserMaxSeq(
                            advance.userId(),
                            advance.conversationId(),
                            advance.maxSeq(),
                            advance.minBatchSeq(),
                            advance.unreadSeqs());
                    userMaxSeqPersistenceWriter.enqueue(advance.userId(), advance.conversationId(), advance.maxSeq());
                }
            } else {
                conversationStateStore.advanceUserMaxSeqBatch(userAdvances);
                for (ConversationStateStore.UserMaxSeqAdvance advance : userAdvances) {
                    userMaxSeqPersistenceWriter.enqueue(advance.userId(), advance.conversationId(), advance.maxSeq());
                }
            }
        }
        if (conversationStateStore != null && !convPublished.isEmpty()) {
            if (hasVersionedGroupPublish) {
                if (convPublished.size() == 1) {
                    Map.Entry<String, ConversationStateStore.PublishedProgress> single =
                            convPublished.entrySet().iterator().next();
                    conversationStateStore.advanceConversationPublished(
                            single.getKey(),
                            single.getValue().seq(),
                            single.getValue().membershipVersion());
                } else {
                    conversationStateStore.advanceConversationPublishedBatch(convPublished);
                }
            } else if (convPublished.size() == 1) {
                Map.Entry<String, ConversationStateStore.PublishedProgress> single =
                        convPublished.entrySet().iterator().next();
                conversationStateStore.setConversationMaxSeq(single.getKey(), single.getValue().seq());
            } else {
                Map<String, Long> plainMaxSeqs = new LinkedHashMap<>(convPublished.size());
                convPublished.forEach((convId, progress) -> plainMaxSeqs.put(convId, progress.seq()));
                conversationStateStore.setConversationMaxSeqBatch(plainMaxSeqs);
            }
        }

        // Stage 5: 瞬时消息、单聊/通知 DELIVERY 与按 (groupId, convId, membershipVersion) 拆分的 GROUP_FANOUT 发布
        List<KeyedMessage<Message>> allDeliveries = new ArrayList<>();
        List<KeyedMessage<GroupFanoutEvent>> allFanoutJobs = new ArrayList<>();
        List<String> allCompletedKeys = new ArrayList<>();
        for (RunBatch batch : activeBatches) {
            for (EventCtx ctx : batch.transientList) {
                if (ctx.decision().sendDelivery()) {
                    allDeliveries.add(new KeyedMessage<>(ctx.convId(), ctx.msg()));
                }
            }
            Map<GroupVersionKey, List<Message>> groupDeliveries = new LinkedHashMap<>();
            List<EventCtx> orderedStorage = new ArrayList<>(
                    batch.storageMsgList.size() + batch.storageNotificationList.size());
            orderedStorage.addAll(batch.storageMsgList);
            orderedStorage.addAll(batch.storageNotificationList);
            for (EventCtx ctx : orderedStorage) {
                if (!ctx.decision().sendDelivery()) {
                    continue;
                }
                Message msg = ctx.msg();
                if (msg.getChatType() == ChatType.GROUP) {
                    String groupId = msg.getGroupId() == null ? "" : msg.getGroupId();
                    long committedVersion = Math.max(0L, msg.getMembershipVersion());
                    groupDeliveries.computeIfAbsent(
                                    new GroupVersionKey(groupId, ctx.convId(), committedVersion),
                                    ignored -> new ArrayList<>())
                            .add(msg);
                } else {
                    allDeliveries.add(new KeyedMessage<>(ctx.convId(), msg));
                }
            }
            groupDeliveries.forEach((groupVersionKey, messages) -> {
                String groupId = groupVersionKey.groupId();
                String groupConvId = groupVersionKey.conversationId();
                long committedVersion = groupVersionKey.membershipVersion();
                GroupMessageSendPermissionResult permission = requireGroupPermission(groupPermissions, groupId);
                boolean createGroupConversation = permission.getGroupType() == GroupTypeEnum.NORMAL_GROUP
                        && (committedVersion <= 0L
                                || !ConversationStateStore.groupViewReadyValue(committedVersion)
                                        .equals(viewReadyTokens.get(groupConvId)));
                collectGroupFanoutJobs(
                        allFanoutJobs,
                        groupId,
                        groupConvId,
                        messages,
                        permission.getGroupType(),
                        committedVersion,
                        createGroupConversation);
            });
            for (EventCtx ctx : batch.group) {
                allCompletedKeys.add(ctx.inboxKey());
            }
        }
        messageProducer.publishBatch(allDeliveries);
        if (allFanoutJobs.size() == 1) {
            KeyedMessage<GroupFanoutEvent> single = allFanoutJobs.get(0);
            messageProducer.publishGroupFanout(single.key(), single.payload());
        } else if (!allFanoutJobs.isEmpty()) {
            messageProducer.publishGroupFanoutBatch(allFanoutJobs);
        }
        ingressMessageInboxStore.completeBatch(allCompletedKeys, ownerToken);
        for (String completedKey : allCompletedKeys) {
            pendingKeys.remove(completedKey);
        }
    }

    private void releaseSuffixKeys(
            List<RunBatch> batches,
            int cutoffOriginalIndex,
            Set<String> pendingKeys,
            String ownerToken) {
        List<String> suffixKeys = new ArrayList<>();
        for (RunBatch batch : batches) {
            for (EventCtx ctx : batch.group) {
                if (ctx.originalIndex() >= cutoffOriginalIndex && pendingKeys.remove(ctx.inboxKey())) {
                    suffixKeys.add(ctx.inboxKey());
                }
            }
        }
        if (!suffixKeys.isEmpty()) {
            ingressMessageInboxStore.releaseBatch(suffixKeys, ownerToken);
        }
    }

    private List<RunBatch> filterBatchesBeforeIndex(List<RunBatch> batches, int cutoffOriginalIndex) {
        List<RunBatch> filtered = new ArrayList<>(batches.size());
        for (RunBatch batch : batches) {
            List<EventCtx> group = filterBeforeIndex(batch.group, cutoffOriginalIndex);
            if (group.isEmpty()) {
                continue;
            }
            filtered.add(new RunBatch(
                    group,
                    filterBeforeIndex(batch.storageMsgList, cutoffOriginalIndex),
                    filterBeforeIndex(batch.storageNotificationList, cutoffOriginalIndex),
                    filterBeforeIndex(batch.transientList, cutoffOriginalIndex)));
        }
        return filtered;
    }

    private List<EventCtx> filterBeforeIndex(List<EventCtx> items, int cutoffOriginalIndex) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        List<EventCtx> prefix = new ArrayList<>(items.size());
        for (EventCtx ctx : items) {
            if (ctx.originalIndex() < cutoffOriginalIndex) {
                prefix.add(ctx);
            }
        }
        return prefix;
    }

    private List<EventCtx> filterAndSortActive(List<EventCtx> items, Set<Integer> suppressedOriginalIndices) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        List<EventCtx> active = new ArrayList<>(items.size());
        for (EventCtx ctx : items) {
            if (!suppressedOriginalIndices.contains(ctx.originalIndex())) {
                active.add(ctx);
            }
        }
        if (active.size() > 1) {
            active.sort(Comparator.comparingLong(ctx -> ctx.msg().getSeq()));
        }
        return active;
    }

    private void applyCommitResult(Message msg, HistoryCommitResult result) {
        msg.setServerMsgId(result.serverMsgId());
        msg.setSeq(result.seq());
        if (result.sendTime() > 0L) {
            msg.setSendTime(result.sendTime());
            msg.setCreateTime(result.sendTime());
        }
        msg.setConversationId(result.conversationId());
        msg.setMembershipVersion(result.membershipVersion());
        if (result.isReplayed() && result.snapshot() != null) {
            restoreSnapshot(msg, result.snapshot());
        }
    }

    private void restoreSnapshot(Message msg, MessageSlot snapshot) {
        if (snapshot.getSenderName() != null) {
            msg.setSenderNickName(snapshot.getSenderName());
        }
        String receiverId = !isBlank(snapshot.getReceiverId()) ? snapshot.getReceiverId() : snapshot.getRecvId();
        if (!isBlank(receiverId)) {
            msg.setReceiverId(receiverId);
        }
        if (!isBlank(snapshot.getGroupId())) {
            msg.setGroupId(snapshot.getGroupId());
        }
        if (snapshot.getSessionType() != null) {
            ChatType chatType = fromCode(snapshot.getSessionType(), ChatType::fromCode);
            if (chatType != null) {
                msg.setChatType(chatType);
            }
        }
        if (snapshot.getContentType() != null) {
            ContentType contentType = fromCode(snapshot.getContentType(), ContentType::fromCode);
            if (contentType != null) {
                msg.setContentType(contentType);
            }
        }
        if (snapshot.getContent() instanceof byte[] bytes) {
            msg.setContent(bytes);
        } else if (snapshot.getContent() instanceof String text) {
            msg.setContent(text.getBytes(StandardCharsets.UTF_8));
        }
        if (snapshot.getStatus() != null) {
            MessageStatus status = fromCode(snapshot.getStatus(), MessageStatus::fromCode);
            if (status != null) {
                msg.setStatus(status);
            }
        }
        if (snapshot.getPlatformType() != null) {
            PlatformType platformType = fromCode(snapshot.getPlatformType(), PlatformType::fromCode);
            if (platformType != null) {
                msg.setPlatformType(platformType);
            }
        }
        if (snapshot.getUniqueId() != null) {
            msg.setUniqueId(snapshot.getUniqueId());
        }
        if (snapshot.getSource() != null) {
            MessageSource source = fromCode(snapshot.getSource(), MessageSource::fromCode);
            if (source != null) {
                msg.setSource(source);
            }
        }
        if (snapshot.getOptions() != null) {
            msg.setOptions(copyOptions(snapshot.getOptions()));
        }
        if (snapshot.getAttributes() != null) {
            msg.setAttributes(new LinkedHashMap<>(snapshot.getAttributes()));
        }
    }

    private static MessageOptions copyOptions(MessageOptions source) {
        MessageOptions copy = new MessageOptions();
        copy.setNeedHistory(source.getNeedHistory());
        copy.setNeedUnreadCount(source.getNeedUnreadCount());
        copy.setNeedOnlinePush(source.getNeedOnlinePush());
        copy.setNeedOfflinePush(source.getNeedOfflinePush());
        copy.setNotification(source.getNotification());
        return copy;
    }

    private static <T> T fromCode(Integer code, IntFunction<T> mapper) {
        if (code == null) {
            return null;
        }
        try {
            return mapper.apply(code);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private SeqAssignmentResult computeSeqRange(List<EventCtx> messages) {
        long beginSeq = messages.stream().mapToLong(ctx -> ctx.msg().getSeq()).min().orElseThrow();
        long endSeq = messages.stream().mapToLong(ctx -> ctx.msg().getSeq()).max().orElseThrow();
        long lastMaxSeq = Math.max(0L, beginSeq - 1L);
        return new SeqAssignmentResult(beginSeq, endSeq, lastMaxSeq);
    }

    private void collectDirectUserState(
            List<EventCtx> messages,
            long minBatchSeq,
            long maxSeq,
            Map<UserConvKey, PendingUserAdvance> merged) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        String conversationId = messages.get(0).convId();
        for (EventCtx ctx : messages) {
            Message message = ctx.msg();
            if (message.getChatType() == ChatType.GROUP) {
                continue;
            }
            mergeUserAdvance(merged, message.getSenderId(), conversationId, minBatchSeq, maxSeq, null);
            if (message.getReceiverId() != null && !message.getReceiverId().equals(message.getSenderId())) {
                Long unreadSeq = countsTowardUnread(message) ? message.getSeq() : null;
                mergeUserAdvance(merged, message.getReceiverId(), conversationId, minBatchSeq, maxSeq, unreadSeq);
            }
        }
    }

    private void mergeUserAdvance(
            Map<UserConvKey, PendingUserAdvance> merged,
            String userId,
            String conversationId,
            long minBatchSeq,
            long maxSeq,
            Long unreadSeq) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        UserConvKey key = new UserConvKey(userId, conversationId);
        PendingUserAdvance pending = merged.computeIfAbsent(
                key, ignored -> new PendingUserAdvance(minBatchSeq, maxSeq));
        pending.minBatchSeq = Math.min(pending.minBatchSeq, minBatchSeq);
        pending.maxSeq = Math.max(pending.maxSeq, maxSeq);
        if (unreadSeq != null) {
            pending.unreadSeqs.add(unreadSeq);
        }
    }

    private void collectGroupFanoutJobs(
            List<KeyedMessage<GroupFanoutEvent>> target,
            String groupId,
            String conversationId,
            List<Message> groupMessages,
            GroupTypeEnum groupType,
            long membershipVersion,
            boolean createConversation) {
        Message sample = groupMessages == null || groupMessages.isEmpty() ? null : groupMessages.get(0);
        if (groupId == null || groupId.isBlank()) {
            log.warn("Group delivery skipped: groupId is missing, serverMsgId={}",
                    sample == null ? null : sample.getServerMsgId());
            return;
        }
        if (groupType == GroupTypeEnum.SUPER_GROUP) {
            log.debug("Group messages sent in read-fanout mode (SUPER_GROUP): groupId={}, messages={}",
                    groupId, groupMessages.size());
            triggerSuperGroupNudge(groupId, conversationId, groupMessages, membershipVersion);
            return;
        }
        if (membershipVersion <= 0L) {
            throw new IllegalStateException(
                    "Group membership epoch baseline is unavailable: groupId=" + groupId);
        }
        String fanoutKey = groupFanoutPlanner.fanoutKey(groupId);
        for (List<Message> jobMessages : groupFanoutPlanner.partitionMessages(groupMessages)) {
            target.add(new KeyedMessage<>(fanoutKey, buildGroupFanoutEvent(
                    groupId, conversationId, jobMessages, membershipVersion, createConversation)));
        }
    }

    private void triggerSuperGroupNudge(
            String groupId,
            String conversationId,
            List<Message> groupMessages,
            long membershipVersion) {
        if (superGroupSeqNudgeService == null || groupMessages == null || groupMessages.isEmpty()) {
            return;
        }
        long maxSeq = 0L;
        for (Message message : groupMessages) {
            if (message != null && message.getSeq() != null && message.getSeq() > maxSeq) {
                maxSeq = message.getSeq();
            }
        }
        if (maxSeq > 0L) {
            superGroupSeqNudgeService.nudgeIfDue(groupId, conversationId, maxSeq, membershipVersion);
        }
    }

    private ExecutionKey executionKey(EventCtx ctx) {
        return new ExecutionKey(ctx.convId(), ctx.msg().getChatType(), ctx.decision().notification());
    }

    private GroupFanoutEvent buildGroupFanoutEvent(
            String groupId,
            String conversationId,
            List<Message> groupMessages,
            long membershipVersion,
            boolean createConversation) {
        GroupFanoutEvent event = new GroupFanoutEvent();
        event.setJobId(groupFanoutJobId(groupId, conversationId, membershipVersion, groupMessages));
        event.setGroupId(groupId);
        event.setConversationId(conversationId);
        // 群视图创建责任与 seq=1 解耦，由会话视图就绪态决定并在 fanout worker 全部成员页完成后收敛。
        event.setCreateConversation(createConversation);
        event.setMembershipVersion(membershipVersion);
        event.setMessages(groupMessages);
        return event;
    }

    private boolean countsTowardUnread(Message message) {
        return message != null
                && (message.getOptions() == null || !Boolean.FALSE.equals(message.getOptions().getNeedUnreadCount()));
    }

    private static <K, V> Map<K, V> safeMap(Map<K, V> map) {
        return map == null ? Map.of() : map;
    }

    private static String buildFallbackTransientConversationId(Message msg, MessageRouteDecision decision) {
        if (decision.notification()) {
            return ConversationIdUtil.buildNotificationConversationId(msg);
        }
        return ConversationIdUtil.buildConversationId(msg);
    }

    private static MessageHistoryRepository.ClientMessageIdentity buildClientIdentity(String convId, Message message) {
        if (isBlank(convId)
                || message == null
                || isBlank(message.getSenderId())
                || isBlank(message.getClientMsgId())) {
            return null;
        }
        return new MessageHistoryRepository.ClientMessageIdentity(
                convId, message.getSenderId(), message.getClientMsgId());
    }

    /**
     * 按入口升序去重并记录首次原始位置；同时按 {@code serverMsgId} 与业务三元组
     * {@code (canonicalConversationId, senderId, clientMsgId)} 检测批内重放与载荷冲突，
     * 遇到首个确定性格式错误或冲突即截断后续，由调用方先完成前序再统一上报最早失败下标。
     */
    private PreparedBatch prepareUniqueBatch(List<IndexedMessage> accepted) {
        Map<String, UniqueIngressEntry> uniqueByKey = new LinkedHashMap<>(accepted.size());
        Map<MessageHistoryRepository.ClientMessageIdentity, UniqueIngressEntry> uniqueByClientId =
                new LinkedHashMap<>(accepted.size());
        DeterministicFailure earliestFailure = null;
        for (IndexedMessage item : accepted) {
            int origIdx = item.originalIndex();
            Message message = item.message();
            if (isBlank(message.getServerMsgId())) {
                earliestFailure = new DeterministicFailure(origIdx, "Ingress message requires serverMsgId");
                break;
            }
            if (message.getChatType() == ChatType.GROUP
                    && (isBlank(message.getGroupId()) || isBlank(message.getSenderId()))) {
                earliestFailure = new DeterministicFailure(origIdx, "Group ingress requires groupId and senderId");
                break;
            }
            MessageRouteDecision decision = messagePolicyEngine.decide(message);
            if (decision.persistHistory()
                    && (isBlank(message.getSenderId()) || isBlank(message.getClientMsgId()))) {
                earliestFailure = new DeterministicFailure(
                        origIdx, "Persistent ingress message requires senderId and clientMsgId");
                break;
            }
            String convId;
            try {
                convId = ConversationIdUtil.buildCanonicalConversationId(message);
            } catch (IllegalArgumentException ex) {
                if (!decision.persistHistory() && message.getChatType() != null) {
                    convId = buildFallbackTransientConversationId(message, decision);
                } else {
                    earliestFailure = new DeterministicFailure(origIdx, ex.getMessage());
                    break;
                }
            }
            String key = inboxKey(message);
            String fingerprint = MessageSendFingerprint.resolvePayloadFingerprint(message);
            MessageHistoryRepository.ClientMessageIdentity clientIdentity = buildClientIdentity(convId, message);
            UniqueIngressEntry existing = uniqueByKey.get(key);
            if (existing == null && clientIdentity != null) {
                existing = uniqueByClientId.get(clientIdentity);
            }
            if (existing != null) {
                if (!existing.payloadFingerprint().equals(fingerprint)) {
                    earliestFailure = new DeterministicFailure(
                            origIdx, "Duplicate message identity carries conflicting ingress payload");
                    break;
                }
                continue;
            }
            UniqueIngressEntry created = new UniqueIngressEntry(key, fingerprint, convId, decision, message, origIdx);
            uniqueByKey.put(key, created);
            if (clientIdentity != null) {
                uniqueByClientId.put(clientIdentity, created);
            }
        }
        return new PreparedBatch(new ArrayList<>(uniqueByKey.values()), earliestFailure);
    }

    /**
     * 批量校验群消息发送权限。
     *
     * <p>对被当前群权限拒绝的持久化消息，按规范业务三元组回查历史映射：
     * 已提交的同指纹重放标记为 {@code replayOnly} 放行进入 {@code commitBatch} 恢复原快照与原版本；
     * 指纹冲突或无历史映射的新非法发送按最早原始下标拒绝。</p>
     */
    private GroupPermissionOutcome validateGroupSendPermissions(List<ClaimedIngressEntry> entries) {
        Map<String, List<ClaimedIngressEntry>> entriesByGroup = new LinkedHashMap<>();
        DeterministicFailure earliestDenied = null;
        for (ClaimedIngressEntry entry : entries) {
            Message message = entry.message();
            if (message.getChatType() != ChatType.GROUP) {
                continue;
            }
            entriesByGroup.computeIfAbsent(message.getGroupId(), ignored -> new ArrayList<>()).add(entry);
        }
        Map<String, GroupMessageSendPermissionResult> results = new LinkedHashMap<>();
        Set<String> replayOnlyInboxKeys = new LinkedHashSet<>();
        for (Map.Entry<String, List<ClaimedIngressEntry>> groupEntry : entriesByGroup.entrySet()) {
            String groupId = groupEntry.getKey();
            List<ClaimedIngressEntry> groupEntries = groupEntry.getValue();
            int groupMinOrigIdx = groupEntries.get(0).firstOriginalIndex();
            if (earliestDenied != null && groupMinOrigIdx >= earliestDenied.originalIndex()) {
                continue;
            }
            Set<String> uniqueSenders = new LinkedHashSet<>(groupEntries.size());
            for (ClaimedIngressEntry entry : groupEntries) {
                uniqueSenders.add(entry.message().getSenderId());
            }
            List<String> uniqueSenderIds = new ArrayList<>(uniqueSenders);
            // 群发送授权统一由 postbook 版本化权威缓存裁决，消费侧不再维护独立未失效的正授权缓存。
            GroupMessageSendPermissionResult result =
                    groupMembershipFacade.checkSendPermissions(groupId, uniqueSenderIds);
            if (result == null || result.getGroupType() == null) {
                throw new IllegalStateException("Group send permission provider returned incomplete result");
            }
            results.put(groupId, result);

            List<ClaimedIngressEntry> deniedCandidates = new ArrayList<>();
            for (ClaimedIngressEntry entry : groupEntries) {
                String senderId = entry.message().getSenderId();
                GroupMessageSendPermissionDecision decision = result.decisionFor(senderId);
                if (decision == null || !decision.isAllowed()) {
                    deniedCandidates.add(entry);
                }
            }
            if (deniedCandidates.isEmpty()) {
                continue;
            }

            List<MessageHistoryRepository.ClientMessageIdentity> deniedIdentities = new ArrayList<>();
            Map<String, MessageHistoryRepository.ClientMessageIdentity> identityByInboxKey =
                    new LinkedHashMap<>(deniedCandidates.size());
            for (ClaimedIngressEntry candidate : deniedCandidates) {
                if (!candidate.decision().persistHistory()) {
                    continue;
                }
                MessageHistoryRepository.ClientMessageIdentity identity =
                        buildClientIdentity(candidate.conversationId(), candidate.message());
                if (identity != null) {
                    deniedIdentities.add(identity);
                    identityByInboxKey.put(candidate.inboxKey(), identity);
                }
            }
            Map<MessageHistoryRepository.ClientMessageIdentity, MessageIdMapping> existingMappings =
                    (messageHistoryRepository == null || deniedIdentities.isEmpty())
                            ? Map.of()
                            : safeMap(messageHistoryRepository.findMappingsByClientIdentities(deniedIdentities));

            for (ClaimedIngressEntry candidate : deniedCandidates) {
                MessageHistoryRepository.ClientMessageIdentity identity =
                        identityByInboxKey.get(candidate.inboxKey());
                MessageIdMapping mapping = identity == null ? null : existingMappings.get(identity);
                if (mapping == null) {
                    String senderId = candidate.message().getSenderId();
                    GroupMessageSendPermissionDecision decision = result.decisionFor(senderId);
                    earliestDenied = earlierFailure(
                            earliestDenied,
                            new DeterministicFailure(
                                    candidate.firstOriginalIndex(),
                                    "Group ingress sender is not allowed: groupId="
                                            + groupId + ", senderId=" + senderId + ", permission="
                                            + (decision == null ? "MISSING" : decision.permission().name())));
                    continue;
                }
                String storedFingerprint = mapping.getPayloadFingerprint();
                if (!isBlank(storedFingerprint)
                        && !Objects.equals(candidate.payloadFingerprint(), storedFingerprint)) {
                    earliestDenied = earlierFailure(
                            earliestDenied,
                            new DeterministicFailure(
                                    candidate.firstOriginalIndex(),
                                    "Conflicting ingress payload against persisted message identity: conversationId="
                                            + candidate.conversationId() + ", serverMsgId=" + mapping.getServerMsgId()));
                    continue;
                }
                replayOnlyInboxKeys.add(candidate.inboxKey());
            }
        }
        return new GroupPermissionOutcome(results, replayOnlyInboxKeys, earliestDenied);
    }

    /**
     * 批量 claim 收件箱租约。出现 CONFLICT 时记录首个冲突的原始位置、释放冲突项及之后的已获租约，
     * 并在确认冲突前序无活跃 IN_PROGRESS 租约后返回待执行前缀；任意存储/契约异常按系统失败上抛。
     */
    private ClaimOutcome acquireClaims(
            List<UniqueIngressEntry> initialEntries,
            String ownerToken,
            DeterministicFailure initialFailure) {
        List<UniqueIngressEntry> activeEntries = initialEntries;
        DeterministicFailure earliestFailure = initialFailure;
        long deadlineMillis = System.currentTimeMillis() + MAX_INBOX_LEASE_WAIT_MS;
        List<String> keysToReleaseOnError = List.of();
        try {
            while (!activeEntries.isEmpty()) {
                int activeSize = activeEntries.size();
                List<IngressMessageInboxStore.ClaimRequest> requests = new ArrayList<>(activeSize);
                List<String> requestedKeys = new ArrayList<>(activeSize);
                for (UniqueIngressEntry entry : activeEntries) {
                    requests.add(new IngressMessageInboxStore.ClaimRequest(
                            entry.inboxKey(),
                            entry.payloadFingerprint()));
                    requestedKeys.add(entry.inboxKey());
                }
                keysToReleaseOnError = requestedKeys;
                long now = System.currentTimeMillis();
                List<IngressMessageInboxStore.Claim> claims =
                        ingressMessageInboxStore.claimBatch(requests, ownerToken, now);
                if (claims == null || claims.size() != activeSize) {
                    throw new IllegalStateException("Ingress inbox returned incomplete claim batch");
                }
                for (int i = 0; i < claims.size(); i++) {
                    IngressMessageInboxStore.Claim claim = claims.get(i);
                    if (claim == null || claim.status() == null || !requestedKeys.get(i).equals(claim.key())) {
                        throw new IllegalStateException("Ingress inbox returned mismatched claim identity");
                    }
                }
                int conflictPos = -1;
                for (int i = 0; i < claims.size(); i++) {
                    if (claims.get(i).status() == IngressMessageInboxStore.ClaimStatus.CONFLICT) {
                        conflictPos = i;
                        break;
                    }
                }
                int prefixLimit = conflictPos >= 0 ? conflictPos : claims.size();
                if (conflictPos >= 0) {
                    earliestFailure = earlierFailure(
                            earliestFailure,
                            new DeterministicFailure(
                                    activeEntries.get(conflictPos).firstOriginalIndex(),
                                    "Stable serverMsgId carries conflicting ingress payload"));
                }
                boolean hasInProgress = false;
                long earliestLease = Long.MAX_VALUE;
                for (int i = 0; i < prefixLimit; i++) {
                    IngressMessageInboxStore.Claim claim = claims.get(i);
                    if (claim.status() == IngressMessageInboxStore.ClaimStatus.IN_PROGRESS) {
                        hasInProgress = true;
                        earliestLease = Math.min(earliestLease, claim.leaseUntil());
                    }
                }
                if (!hasInProgress) {
                    List<ClaimedIngressEntry> acquiredPrefix = new ArrayList<>(prefixLimit);
                    List<String> prefixAcquiredKeys = new ArrayList<>(prefixLimit);
                    for (int i = 0; i < prefixLimit; i++) {
                        IngressMessageInboxStore.Claim claim = claims.get(i);
                        if (claim.status() == IngressMessageInboxStore.ClaimStatus.ACQUIRED) {
                            UniqueIngressEntry entry = activeEntries.get(i);
                            acquiredPrefix.add(new ClaimedIngressEntry(
                                    entry.inboxKey(),
                                    entry.payloadFingerprint(),
                                    entry.conversationId(),
                                    entry.decision(),
                                    entry.message(),
                                    entry.firstOriginalIndex()));
                            prefixAcquiredKeys.add(entry.inboxKey());
                        }
                    }
                    List<String> trailingAcquiredKeys = new ArrayList<>();
                    for (int i = prefixLimit; i < claims.size(); i++) {
                        if (claims.get(i).status() == IngressMessageInboxStore.ClaimStatus.ACQUIRED) {
                            trailingAcquiredKeys.add(claims.get(i).key());
                        }
                    }
                    // 若释放尾项失败，仅对尚未释放的前序已获租约兜底释放，避免重复释放尾项或自抑制异常。
                    keysToReleaseOnError = prefixAcquiredKeys;
                    if (!trailingAcquiredKeys.isEmpty()) {
                        ingressMessageInboxStore.releaseBatch(trailingAcquiredKeys, ownerToken);
                    }
                    return new ClaimOutcome(acquiredPrefix, earliestFailure);
                }
                List<String> acquiredKeys = new ArrayList<>();
                for (IngressMessageInboxStore.Claim claim : claims) {
                    if (claim.status() == IngressMessageInboxStore.ClaimStatus.ACQUIRED) {
                        acquiredKeys.add(claim.key());
                    }
                }
                keysToReleaseOnError = List.of();
                if (!acquiredKeys.isEmpty()) {
                    ingressMessageInboxStore.releaseBatch(acquiredKeys, ownerToken);
                }
                long remainingBudget = deadlineMillis - System.currentTimeMillis();
                if (remainingBudget <= 0L) {
                    throw new IllegalStateException("Timed out waiting for ingress inbox lease");
                }
                if (conflictPos >= 0) {
                    activeEntries = new ArrayList<>(activeEntries.subList(0, conflictPos));
                }
                waitForLease(Math.min(Math.max(1L, earliestLease - now), remainingBudget));
            }
            return new ClaimOutcome(List.of(), earliestFailure);
        } catch (RuntimeException exception) {
            // claimBatch 可能部分取得租约后才失败；release 仅作用于当前 owner。
            releaseLeasesQuietly(keysToReleaseOnError, ownerToken, exception);
            throw exception;
        }
    }

    private static DeterministicFailure earlierFailure(
            DeterministicFailure current,
            DeterministicFailure candidate) {
        if (candidate == null) {
            return current;
        }
        if (current == null || candidate.originalIndex() < current.originalIndex()) {
            return candidate;
        }
        return current;
    }

    private void waitForLease(long remainingMillis) {
        try {
            Thread.sleep(Math.max(1L, Math.min(1_000L, remainingMillis)));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for ingress inbox lease", exception);
        }
    }

    private String inboxKey(Message message) {
        return RedisKeys.ingressMessageInbox(
                MessageSendFingerprint.serverMessageIdHash(message.getServerMsgId()));
    }

    /**
     * 批量校验并保障本批需要维护会话视图的规范会话：
     * 热会话命中 Redis {@code conv:view_ready} 时零 Dubbo RPC 跳过；
     * 未就绪的 {@code PRIVATE} 会话合并为单次批量 RPC 交由 {@code postbook} 幂等补建，
     * 仅对确认全参与者就绪的会话执行 CAS 标记；{@code NORMAL_GROUP} 返回令牌供 Stage 5 写入 fanout 任务，
     * {@code SUPER_GROUP}、{@code NOTIFICATION} 与瞬时消息不触发视图创建。
     */
    private Map<String, String> ensureConversationsIfNeeded(
            List<RunBatch> batches,
            Map<String, GroupMessageSendPermissionResult> groupPermissions) {
        Map<String, EnsureSingleConversationRequest> privateByConv = new LinkedHashMap<>();
        Set<String> checkConvIds = new LinkedHashSet<>();
        for (RunBatch batch : batches) {
            if (!batch.storageMsgList.isEmpty() && batch.seqBatch != null) {
                EventCtx sample = batch.storageMsgList.get(0);
                if (sample.msg().getChatType() == ChatType.PRIVATE) {
                    String convId = sample.convId();
                    long triggerSeq = batch.seqBatch.endSeq();
                    EnsureSingleConversationRequest existing = privateByConv.get(convId);
                    if (existing == null) {
                        EnsureSingleConversationRequest req = new EnsureSingleConversationRequest();
                        req.setSenderId(sample.msg().getSenderId());
                        req.setReceiverId(sample.msg().getReceiverId());
                        req.setConversationId(convId);
                        req.setConversationType(ChatType.PRIVATE.getCode());
                        req.setTriggerSeq(triggerSeq);
                        privateByConv.put(convId, req);
                    } else if (triggerSeq > existing.getTriggerSeq()) {
                        existing.setTriggerSeq(triggerSeq);
                    }
                    checkConvIds.add(convId);
                }
            }
            collectNormalGroupConversationIds(batch.storageMsgList, groupPermissions, checkConvIds);
            collectNormalGroupConversationIds(batch.storageNotificationList, groupPermissions, checkConvIds);
        }
        if (checkConvIds.isEmpty()) {
            return Map.of();
        }
        Map<String, String> viewReadyTokens = conversationStateStore == null
                ? Map.of()
                : safeTokens(conversationStateStore.getConversationViewReadyTokens(checkConvIds));

        if (!privateByConv.isEmpty()) {
            List<EnsureSingleConversationRequest> unconfirmed = new ArrayList<>(privateByConv.size());
            List<String> coldMissingIds = new ArrayList<>();
            Map<String, String> expectedTokens = new LinkedHashMap<>(privateByConv.size());
            for (EnsureSingleConversationRequest req : privateByConv.values()) {
                String convId = req.getConversationId();
                String token = viewReadyTokens.get(convId);
                if (!ConversationStateStore.VIEW_READY_VALUE.equals(token)) {
                    unconfirmed.add(req);
                    if (token == null) {
                        coldMissingIds.add(convId);
                    } else {
                        expectedTokens.put(convId, token);
                    }
                }
            }
            if (!unconfirmed.isEmpty()) {
                Set<String> probeFailedIds = Set.of();
                if (!coldMissingIds.isEmpty() && conversationStateStore != null) {
                    try {
                        // 冷未命中在调用 postbook 前原子占位非空探针 P:<uuid>，消除删除失效令牌淘汰后的 null->R ABA 风险。
                        Map<String, String> claimed = safeTokens(
                                conversationStateStore.claimConversationViewProbeTokensIfAbsent(coldMissingIds));
                        expectedTokens.putAll(claimed);
                    } catch (RuntimeException ex) {
                        probeFailedIds = new LinkedHashSet<>(coldMissingIds);
                        log.warn("占位单聊视图就绪冷探针失败，本次仅补建视图不回写就绪标记: conversations={}",
                                coldMissingIds.size(), ex);
                    }
                }
                if (conversationService == null) {
                    throw new IllegalStateException("ConversationService is unavailable for ingress conversation creation");
                }
                Set<String> confirmed = conversationService.ensureSingleChatConversations(unconfirmed);
                if (confirmed != null && !confirmed.isEmpty() && conversationStateStore != null) {
                    List<ConversationStateStore.ViewReadyCasUpdate> casUpdates = new ArrayList<>(confirmed.size());
                    for (String convId : confirmed) {
                        if (!privateByConv.containsKey(convId) || probeFailedIds.contains(convId)) {
                            continue;
                        }
                        String expected = expectedTokens.get(convId);
                        // 观测到删除进行中令牌 DEL:* 时严禁尝试回写就绪态。
                        if (expected != null && expected.startsWith(ConversationStateStore.VIEW_DELETE_PENDING_PREFIX)) {
                            continue;
                        }
                        casUpdates.add(new ConversationStateStore.ViewReadyCasUpdate(
                                convId, expected, ConversationStateStore.VIEW_READY_VALUE));
                    }
                    if (!casUpdates.isEmpty()) {
                        try {
                            conversationStateStore.markConversationViewsReadyIfUnchanged(casUpdates);
                        } catch (RuntimeException ex) {
                            log.warn("写入会话视图就绪缓存失败，后续消息将继续幂等确认: conversations={}",
                                    casUpdates.size(), ex);
                        }
                    }
                }
            }
        }
        return viewReadyTokens;
    }

    private void collectNormalGroupConversationIds(
            List<EventCtx> entries,
            Map<String, GroupMessageSendPermissionResult> groupPermissions,
            Set<String> target) {
        if (entries == null || entries.isEmpty()) {
            return;
        }
        for (EventCtx ctx : entries) {
            if (!ctx.decision().sendDelivery() || ctx.msg().getChatType() != ChatType.GROUP) {
                continue;
            }
            String groupId = ctx.msg().getGroupId();
            if (groupId == null || groupId.isBlank()) {
                continue;
            }
            GroupMessageSendPermissionResult permission = requireGroupPermission(groupPermissions, groupId);
            if (permission.getGroupType() == GroupTypeEnum.NORMAL_GROUP) {
                target.add(ctx.convId());
            }
        }
    }

    private static Map<String, String> safeTokens(Map<String, String> tokens) {
        return tokens == null ? Map.of() : tokens;
    }

    private GroupMessageSendPermissionResult requireGroupPermission(
            Map<String, GroupMessageSendPermissionResult> permissions,
            String groupId) {
        GroupMessageSendPermissionResult result = permissions.get(groupId);
        if (result == null || result.getGroupType() == null) {
            throw new IllegalStateException("Missing validated group send context: " + groupId);
        }
        return result;
    }

    private String groupFanoutJobId(
            String groupId,
            String conversationId,
            long membershipVersion,
            List<Message> messages) {
        try {
            List<Message> sorted = new ArrayList<>(messages);
            sorted.sort(Comparator
                    .comparing((Message m) -> m == null || m.getSeq() == null ? 0L : m.getSeq())
                    .thenComparing(m -> m == null ? "" : Objects.toString(m.getServerMsgId(), "")));
            StringBuilder identity = new StringBuilder()
                    .append(groupId.length()).append(':').append(groupId)
                    .append('|').append(conversationId.length()).append(':').append(conversationId)
                    .append("|v:").append(membershipVersion);
            for (Message message : sorted) {
                long seq = message == null || message.getSeq() == null ? 0L : message.getSeq();
                String serverMsgId = message == null ? "" : Objects.toString(message.getServerMsgId(), "");
                identity.append('|').append(seq).append(':')
                        .append(serverMsgId.length()).append(':').append(serverMsgId);
            }
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(identity.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private record IndexedMessage(
            int originalIndex,
            Message message) {
    }

    private record UniqueIngressEntry(
            String inboxKey,
            String payloadFingerprint,
            String conversationId,
            MessageRouteDecision decision,
            Message message,
            int firstOriginalIndex) {
    }

    private record ClaimedIngressEntry(
            String inboxKey,
            String payloadFingerprint,
            String conversationId,
            MessageRouteDecision decision,
            Message message,
            int firstOriginalIndex) {
    }

    private record DeterministicFailure(
            int originalIndex,
            String reason) {
        BatchMessageProcessingException toException() {
            return BatchMessageProcessingException.nonRetryable(originalIndex, reason);
        }
    }

    private record PreparedBatch(
            List<UniqueIngressEntry> uniqueEntries,
            DeterministicFailure earliestFailure) {
    }

    private record ClaimOutcome(
            List<ClaimedIngressEntry> acquiredEntries,
            DeterministicFailure earliestFailure) {
    }

    private record GroupPermissionOutcome(
            Map<String, GroupMessageSendPermissionResult> permissions,
            Set<String> replayOnlyInboxKeys,
            DeterministicFailure earliestFailure) {
    }

    private record GroupVersionKey(
            String groupId,
            String conversationId,
            long membershipVersion) {
    }

    /**
     * 路由决策结果与原始事件的绑定，避免对同一条消息重复调用 decide()
     */
    private record EventCtx(
            Message msg,
            String convId,
            MessageRouteDecision decision,
            String inboxKey,
            int originalIndex,
            String payloadFingerprint,
            boolean replayOnly) {
    }

    /** 节点内分组身份，不进入 wire；隔离不同会话和不同创建/状态更新语义。 */
    private record ExecutionKey(
            String conversationId,
            ChatType chatType,
            boolean notification) {
    }

    private record SeqAssignmentResult(
            long beginSeq,
            long endSeq,
            long lastMaxSeq) {
    }

    private record UserConvKey(
            String userId,
            String conversationId) {
    }

    private static final class PendingUserAdvance {
        long minBatchSeq;
        long maxSeq;
        final List<Long> unreadSeqs = new ArrayList<>();

        PendingUserAdvance(long minBatchSeq, long maxSeq) {
            this.minBatchSeq = minBatchSeq;
            this.maxSeq = maxSeq;
        }
    }

    private static final class RunBatch {
        final List<EventCtx> group;
        final List<EventCtx> storageMsgList;
        final List<EventCtx> storageNotificationList;
        final List<EventCtx> transientList;
        SeqAssignmentResult seqBatch;
        SeqAssignmentResult notificationSeqBatch;

        RunBatch(
                List<EventCtx> group,
                List<EventCtx> storageMsgList,
                List<EventCtx> storageNotificationList,
                List<EventCtx> transientList) {
            this.group = group;
            this.storageMsgList = storageMsgList;
            this.storageNotificationList = storageNotificationList;
            this.transientList = transientList;
        }
    }
}
