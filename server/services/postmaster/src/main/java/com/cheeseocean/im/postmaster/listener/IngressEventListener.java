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
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.history.HistoryCommitInput;
import com.cheeseocean.im.common.core.history.HistoryCommitResult;
import com.cheeseocean.im.common.core.history.HistoryIdentityConflictException;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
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
import com.cheeseocean.im.postmaster.service.GroupMembershipFacade;
import com.cheeseocean.im.postmaster.service.MessagePolicyEngine;
import com.cheeseocean.im.postmaster.service.MessageRouteDecision;
import com.cheeseocean.im.postmaster.service.UserMaxSeqPersistenceWriter;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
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

    private final IngressPostCommitFanoutCoordinator fanoutCoordinator;
    private final GroupMembershipFacade groupMembershipFacade;
    private final MessagePolicyEngine messagePolicyEngine;
    private final ConversationViewReadyCoordinator viewReadyCoordinator;
    private final IngressHotStateUpdater hotStateUpdater;
    private final IngressInboxCoordinator inboxCoordinator;
    private final MessageHistoryRepository messageHistoryRepository;
    private final IngressSendRejectionNotifier sendRejectionNotifier;
    private final boolean crossConversationBatchEnabled;
    @DubboReference(check = false, retries = 0)
    private ConversationService conversationService;

    /**
     * Spring 主注入构造器。
     */
    @Autowired
    public IngressEventListener(
            IngressPostCommitFanoutCoordinator fanoutCoordinator,
            GroupMembershipFacade groupMembershipFacade,
            MessagePolicyEngine messagePolicyEngine,
            ConversationViewReadyCoordinator viewReadyCoordinator,
            IngressHotStateUpdater hotStateUpdater,
            IngressInboxCoordinator inboxCoordinator,
            MessageHistoryRepository messageHistoryRepository,
            ObjectProvider<IngressSendRejectionNotifier> sendRejectionNotifierProvider,
            @Value("${cheeseim.postmaster.ingress.cross-conversation-batch-enabled:true}")
            boolean crossConversationBatchEnabled) {
        this(
                fanoutCoordinator,
                groupMembershipFacade,
                messagePolicyEngine,
                viewReadyCoordinator,
                hotStateUpdater,
                inboxCoordinator,
                messageHistoryRepository,
                sendRejectionNotifierProvider == null ? null : sendRejectionNotifierProvider.getIfAvailable(),
                crossConversationBatchEnabled);
    }

    /**
     * 兼容直接传入协调器且未装配发送拒绝通知器的构造器。
     */
    public IngressEventListener(
            IngressPostCommitFanoutCoordinator fanoutCoordinator,
            GroupMembershipFacade groupMembershipFacade,
            MessagePolicyEngine messagePolicyEngine,
            ConversationViewReadyCoordinator viewReadyCoordinator,
            IngressHotStateUpdater hotStateUpdater,
            IngressInboxCoordinator inboxCoordinator,
            MessageHistoryRepository messageHistoryRepository,
            boolean crossConversationBatchEnabled) {
        this(
                fanoutCoordinator,
                groupMembershipFacade,
                messagePolicyEngine,
                viewReadyCoordinator,
                hotStateUpdater,
                inboxCoordinator,
                messageHistoryRepository,
                (IngressSendRejectionNotifier) null,
                crossConversationBatchEnabled);
    }

    /**
     * 完整协作者构造器，供 Spring 主构造器与测试复用。
     */
    public IngressEventListener(
            IngressPostCommitFanoutCoordinator fanoutCoordinator,
            GroupMembershipFacade groupMembershipFacade,
            MessagePolicyEngine messagePolicyEngine,
            ConversationViewReadyCoordinator viewReadyCoordinator,
            IngressHotStateUpdater hotStateUpdater,
            IngressInboxCoordinator inboxCoordinator,
            MessageHistoryRepository messageHistoryRepository,
            IngressSendRejectionNotifier sendRejectionNotifier,
            boolean crossConversationBatchEnabled) {
        this.fanoutCoordinator = fanoutCoordinator;
        this.groupMembershipFacade = groupMembershipFacade;
        this.messagePolicyEngine = messagePolicyEngine;
        this.viewReadyCoordinator = viewReadyCoordinator;
        this.hotStateUpdater = hotStateUpdater;
        this.inboxCoordinator = inboxCoordinator;
        this.messageHistoryRepository = messageHistoryRepository;
        this.sendRejectionNotifier = sendRejectionNotifier;
        this.crossConversationBatchEnabled = crossConversationBatchEnabled;
    }

    /**
     * 兼容直接传入底层状态、异步写回与收件箱端口的测试构造器。
     */
    public IngressEventListener(
            IngressPostCommitFanoutCoordinator fanoutCoordinator,
            GroupMembershipFacade groupMembershipFacade,
            MessagePolicyEngine messagePolicyEngine,
            ConversationStateStore conversationStateStore,
            UserMaxSeqPersistenceWriter userMaxSeqPersistenceWriter,
            IngressMessageInboxStore ingressMessageInboxStore,
            MessageHistoryRepository messageHistoryRepository,
            boolean crossConversationBatchEnabled) {
        this(
                fanoutCoordinator,
                groupMembershipFacade,
                messagePolicyEngine,
                conversationStateStore,
                userMaxSeqPersistenceWriter,
                ingressMessageInboxStore,
                messageHistoryRepository,
                null,
                crossConversationBatchEnabled);
    }

    /**
     * 支持注入发送拒绝通知器的测试构造器。
     */
    public IngressEventListener(
            IngressPostCommitFanoutCoordinator fanoutCoordinator,
            GroupMembershipFacade groupMembershipFacade,
            MessagePolicyEngine messagePolicyEngine,
            ConversationStateStore conversationStateStore,
            UserMaxSeqPersistenceWriter userMaxSeqPersistenceWriter,
            IngressMessageInboxStore ingressMessageInboxStore,
            MessageHistoryRepository messageHistoryRepository,
            IngressSendRejectionNotifier sendRejectionNotifier,
            boolean crossConversationBatchEnabled) {
        this(
                fanoutCoordinator,
                groupMembershipFacade,
                messagePolicyEngine,
                new ConversationViewReadyCoordinator(conversationStateStore),
                new IngressHotStateUpdater(conversationStateStore, userMaxSeqPersistenceWriter),
                new IngressInboxCoordinator(ingressMessageInboxStore),
                messageHistoryRepository,
                sendRejectionNotifier,
                crossConversationBatchEnabled);
    }

    // 包级可见，供测试注入 ConversationService（生产路径由 @DubboReference 注入字段）。
    IngressEventListener(
            IngressPostCommitFanoutCoordinator fanoutCoordinator,
            GroupMembershipFacade groupMembershipFacade,
            MessagePolicyEngine messagePolicyEngine,
            IngressMessageInboxStore ingressMessageInboxStore,
            MessageHistoryRepository messageHistoryRepository,
            ConversationService conversationService) {
        this(
                fanoutCoordinator,
                groupMembershipFacade,
                messagePolicyEngine,
                (ConversationStateStore) null,
                null,
                ingressMessageInboxStore,
                messageHistoryRepository,
                false);
        this.conversationService = conversationService;
    }

    /**
     * 消费 {@code INGRESS} 批次，按规范会话身份分流并在历史库本地事务内完成定序与持久化。
     *
     * <p>队列 key 只保证分区顺序，不能代表批次内每条消息的领域会话身份；
     * 内部已按 canonical 会话分组并批量 claim inbox，设为 {@code groupByKey=false}
     * 避免框架把整批拆碎成单条调用。</p>
     */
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
        List<IndexedMessage> accepted = filterAcceptedMessages(msgs);
        if (accepted.isEmpty()) {
            return;
        }
        recordQueueWaitMetrics(accepted);

        PreparedBatch prepared = prepareUniqueBatch(accepted);
        if (prepared.uniqueEntries().isEmpty()) {
            if (prepared.earliestFailure() != null) {
                throw prepared.earliestFailure().toException();
            }
            return;
        }

        String ownerToken = IdGenerator.generateUUID();
        ClaimOutcome claimOutcome = claimUniqueEntries(prepared.uniqueEntries(), ownerToken);
        DeterministicFailure earliestFailure = earlierFailure(
                prepared.earliestFailure(), claimOutcome.conflictFailure());
        List<IngressEntry> processingEntries = claimOutcome.acquiredEntries();
        if (processingEntries.isEmpty()) {
            if (earliestFailure != null) {
                throw earliestFailure.toException();
            }
            return;
        }

        Set<String> pendingKeys = new LinkedHashSet<>(processingEntries.size());
        for (IngressEntry entry : processingEntries) {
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
            inboxCoordinator.releaseKeysQuietly(pendingKeys, ownerToken, exception);
            throw exception;
        }
        if (earliestFailure != null) {
            if (earliestFailure.rejectedSend() != null && sendRejectionNotifier != null) {
                sendRejectionNotifier.notifyRejected(earliestFailure.rejectedSend());
            }
            throw earliestFailure.toException();
        }
    }

    private List<IndexedMessage> filterAcceptedMessages(List<Message> msgs) {
        List<IndexedMessage> accepted = new ArrayList<>(msgs.size());
        for (int i = 0; i < msgs.size(); i++) {
            Message msg = msgs.get(i);
            if (msg != null) {
                accepted.add(new IndexedMessage(i, msg));
            }
        }
        return accepted;
    }

    private void recordQueueWaitMetrics(List<IndexedMessage> accepted) {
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
    }

    private ClaimOutcome claimUniqueEntries(List<IngressEntry> uniqueEntries, String ownerToken) {
        List<IngressInboxCoordinator.ClaimCandidate> candidates = new ArrayList<>(uniqueEntries.size());
        Map<String, IngressEntry> entriesByKey = new LinkedHashMap<>(uniqueEntries.size());
        for (IngressEntry entry : uniqueEntries) {
            candidates.add(new IngressInboxCoordinator.ClaimCandidate(
                    entry.inboxKey(), entry.payloadFingerprint(), entry.firstOriginalIndex()));
            entriesByKey.put(entry.inboxKey(), entry);
        }
        IngressInboxCoordinator.ClaimBatchResult result = inboxCoordinator.claimBatch(candidates, ownerToken);
        List<IngressEntry> acquired = new ArrayList<>(result.acquiredCandidates().size());
        for (IngressInboxCoordinator.ClaimCandidate candidate : result.acquiredCandidates()) {
            acquired.add(entriesByKey.get(candidate.inboxKey()));
        }
        DeterministicFailure conflictFailure = result.conflictFailure() == null
                ? null
                : new DeterministicFailure(
                        result.conflictFailure().originalIndex(),
                        result.conflictFailure().reason());
        return new ClaimOutcome(acquired, conflictFailure);
    }

    private List<IngressEntry> trimEntriesBeforeCutoffAndReleaseSuffix(
            List<IngressEntry> entries,
            int cutoffOriginalIndex,
            Set<String> pendingKeys,
            String ownerToken) {
        List<IngressEntry> prefixEntries = new ArrayList<>(entries.size());
        List<String> suffixKeys = new ArrayList<>();
        for (IngressEntry entry : entries) {
            if (entry.firstOriginalIndex() < cutoffOriginalIndex) {
                prefixEntries.add(entry);
            } else {
                suffixKeys.add(entry.inboxKey());
            }
        }
        inboxCoordinator.releaseKeys(suffixKeys, ownerToken, pendingKeys);
        return prefixEntries;
    }

    private void handleClaimed(
            List<IngressEntry> processingEntries,
            Map<String, GroupMessageSendPermissionResult> groupPermissions,
            Set<String> replayOnlyInboxKeys,
            String ownerToken,
            Set<String> pendingKeys) {
        Map<String, List<List<EventCtx>>> groups = new LinkedHashMap<>();
        for (IngressEntry entry : processingEntries) {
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
     * 统一提交与投递管线：事务定序落盘 -> 维护会话视图 -> 推进热状态 -> 扇出投递并完成收件箱。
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

        Set<Integer> suppressedOriginalIndices = commitPersistentMessages(
                batches, orderedPersistent, groupPermissions, ownerToken, pendingKeys);
        List<RunBatch> activeBatches = buildActiveBatches(batches, suppressedOriginalIndices);

        // Stage 4a: 会话视图维护（严格位于历史提交之后、热水位暴露与投递之前）
        Map<String, String> viewReadyTokens = ensureConversationsIfNeeded(activeBatches, groupPermissions);

        // Stage 4b: 推进用户与会话热水位
        advanceHotState(activeBatches);

        // Stage 5: 发布投递与群扩散任务并在取得发布 ACK 后完成 inbox
        publishAndComplete(activeBatches, groupPermissions, viewReadyTokens, ownerToken, pendingKeys);
    }

    private Set<Integer> commitPersistentMessages(
            List<RunBatch> batches,
            List<EventCtx> orderedPersistent,
            Map<String, GroupMessageSendPermissionResult> groupPermissions,
            String ownerToken,
            Set<String> pendingKeys) {
        if (orderedPersistent.isEmpty()) {
            return Set.of();
        }
        if (messageHistoryRepository == null) {
            throw new IllegalStateException("MessageHistoryRepository is not configured");
        }
        List<HistoryCommitInput> commitInputs = buildCommitInputs(orderedPersistent, groupPermissions);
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
                    conflictOriginalIndex, SafeLogSanitizer.exceptionSummary(conflictEx), conflictEx);
        }
        ImMetrics.messageStageLatency(OpsConstants.STAGE_HISTORY_PERSIST, System.nanoTime() - commitStart);
        return applyCommitResults(orderedPersistent, commitInputs, commitResults);
    }

    private List<HistoryCommitInput> buildCommitInputs(
            List<EventCtx> orderedPersistent,
            Map<String, GroupMessageSendPermissionResult> groupPermissions) {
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
        return commitInputs;
    }

    private Set<Integer> applyCommitResults(
            List<EventCtx> orderedPersistent,
            List<HistoryCommitInput> commitInputs,
            List<HistoryCommitResult> commitResults) {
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
        return suppressed;
    }

    private List<RunBatch> buildActiveBatches(
            List<RunBatch> batches,
            Set<Integer> suppressedOriginalIndices) {
        List<RunBatch> activeBatches = new ArrayList<>(batches.size());
        for (RunBatch batch : batches) {
            List<EventCtx> activeMsgs = filterAndSortActive(batch.storageMsgList, suppressedOriginalIndices);
            List<EventCtx> activeNotifications = filterAndSortActive(
                    batch.storageNotificationList, suppressedOriginalIndices);
            RunBatch activeBatch = new RunBatch(batch.group, activeMsgs, activeNotifications, batch.transientList);
            if (!activeMsgs.isEmpty()) {
                activeBatch.seqRange = computeSeqRange(activeMsgs);
            }
            activeBatches.add(activeBatch);
        }
        return activeBatches;
    }

    private void advanceHotState(List<RunBatch> activeBatches) {
        List<IngressHotStateUpdater.ConversationMessageBatch> hotBatches = new ArrayList<>(activeBatches.size());
        for (RunBatch batch : activeBatches) {
            if (batch.storageMsgList.isEmpty() || batch.seqRange == null) {
                continue;
            }
            List<Message> messages = new ArrayList<>(batch.storageMsgList.size());
            for (EventCtx ctx : batch.storageMsgList) {
                messages.add(ctx.msg());
            }
            hotBatches.add(new IngressHotStateUpdater.ConversationMessageBatch(
                    batch.storageMsgList.get(0).convId(),
                    batch.seqRange.beginSeq(),
                    batch.seqRange.endSeq(),
                    messages));
        }
        hotStateUpdater.advanceHotState(hotBatches, activeBatches.size() > 1);
    }

    private void publishAndComplete(
            List<RunBatch> activeBatches,
            Map<String, GroupMessageSendPermissionResult> groupPermissions,
            Map<String, String> viewReadyTokens,
            String ownerToken,
            Set<String> pendingKeys) {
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
                        && !viewReadyCoordinator.isGroupViewReady(viewReadyTokens.get(groupConvId), committedVersion);
                fanoutCoordinator.collectGroupFanoutJobs(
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
        fanoutCoordinator.publishAll(allDeliveries, allFanoutJobs);
        inboxCoordinator.completeKeys(allCompletedKeys, ownerToken, pendingKeys);
    }

    private void releaseSuffixKeys(
            List<RunBatch> batches,
            int cutoffOriginalIndex,
            Set<String> pendingKeys,
            String ownerToken) {
        List<String> suffixKeys = new ArrayList<>();
        for (RunBatch batch : batches) {
            for (EventCtx ctx : batch.group) {
                if (ctx.originalIndex() >= cutoffOriginalIndex) {
                    suffixKeys.add(ctx.inboxKey());
                }
            }
        }
        inboxCoordinator.releaseKeys(suffixKeys, ownerToken, pendingKeys);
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

    private SeqRange computeSeqRange(List<EventCtx> messages) {
        long beginSeq = messages.stream().mapToLong(ctx -> ctx.msg().getSeq()).min().orElseThrow();
        long endSeq = messages.stream().mapToLong(ctx -> ctx.msg().getSeq()).max().orElseThrow();
        return new SeqRange(beginSeq, endSeq);
    }

    private ExecutionKey executionKey(EventCtx ctx) {
        return new ExecutionKey(ctx.convId(), ctx.msg().getChatType(), ctx.decision().notification());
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
        Map<String, IngressEntry> uniqueByKey = new LinkedHashMap<>(accepted.size());
        Map<MessageHistoryRepository.ClientMessageIdentity, IngressEntry> uniqueByClientId =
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
                    earliestFailure = new DeterministicFailure(origIdx, SafeLogSanitizer.exceptionSummary(ex));
                    break;
                }
            }
            String key = inboxCoordinator.inboxKey(message);
            String fingerprint = MessageSendFingerprint.resolvePayloadFingerprint(message);
            MessageHistoryRepository.ClientMessageIdentity clientIdentity = buildClientIdentity(convId, message);
            IngressEntry existing = uniqueByKey.get(key);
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
            IngressEntry created = new IngressEntry(key, fingerprint, convId, decision, message, origIdx);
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
    private GroupPermissionOutcome validateGroupSendPermissions(List<IngressEntry> entries) {
        Map<String, List<IngressEntry>> entriesByGroup = new LinkedHashMap<>();
        DeterministicFailure earliestDenied = null;
        for (IngressEntry entry : entries) {
            Message message = entry.message();
            if (message.getChatType() != ChatType.GROUP) {
                continue;
            }
            entriesByGroup.computeIfAbsent(message.getGroupId(), ignored -> new ArrayList<>()).add(entry);
        }
        Map<String, GroupMessageSendPermissionResult> results = new LinkedHashMap<>();
        Set<String> replayOnlyInboxKeys = new LinkedHashSet<>();
        for (Map.Entry<String, List<IngressEntry>> groupEntry : entriesByGroup.entrySet()) {
            String groupId = groupEntry.getKey();
            List<IngressEntry> groupEntries = groupEntry.getValue();
            int groupMinOrigIdx = groupEntries.get(0).firstOriginalIndex();
            if (earliestDenied != null && groupMinOrigIdx >= earliestDenied.originalIndex()) {
                continue;
            }
            Set<String> uniqueSenders = new LinkedHashSet<>(groupEntries.size());
            for (IngressEntry entry : groupEntries) {
                uniqueSenders.add(entry.message().getSenderId());
            }
            // 群发送授权统一由 postbook 版本化权威缓存裁决，消费侧不再维护独立未失效的正授权缓存。
            GroupMessageSendPermissionResult result =
                    groupMembershipFacade.checkSendPermissions(groupId, new ArrayList<>(uniqueSenders));
            if (result == null || result.getGroupType() == null) {
                throw new IllegalStateException("Group send permission provider returned incomplete result");
            }
            results.put(groupId, result);

            List<IngressEntry> deniedCandidates = new ArrayList<>();
            for (IngressEntry entry : groupEntries) {
                GroupMessageSendPermissionDecision decision = result.decisionFor(entry.message().getSenderId());
                if (decision == null || !decision.isAllowed()) {
                    deniedCandidates.add(entry);
                }
            }
            if (deniedCandidates.isEmpty()) {
                continue;
            }

            earliestDenied = resolveDeniedGroupEntries(
                    groupId, result, deniedCandidates, replayOnlyInboxKeys, earliestDenied);
        }
        return new GroupPermissionOutcome(results, replayOnlyInboxKeys, earliestDenied);
    }

    private DeterministicFailure resolveDeniedGroupEntries(
            String groupId,
            GroupMessageSendPermissionResult result,
            List<IngressEntry> deniedCandidates,
            Set<String> replayOnlyInboxKeys,
            DeterministicFailure earliestDenied) {
        List<MessageHistoryRepository.ClientMessageIdentity> deniedIdentities = new ArrayList<>();
        Map<String, MessageHistoryRepository.ClientMessageIdentity> identityByInboxKey =
                new LinkedHashMap<>(deniedCandidates.size());
        for (IngressEntry candidate : deniedCandidates) {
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

        for (IngressEntry candidate : deniedCandidates) {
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
                                        + (decision == null ? "MISSING" : decision.permission().name()),
                                new IngressSendRejectionNotifier.RejectedGroupSend(
                                        candidate.conversationId(),
                                        groupId,
                                        candidate.message().getServerMsgId(),
                                        candidate.message().getClientMsgId(),
                                        senderId,
                                        candidate.message().getChatType(),
                                        decision == null ? null : decision.permission())));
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
        return earliestDenied;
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

    private Map<String, String> ensureConversationsIfNeeded(
            List<RunBatch> batches,
            Map<String, GroupMessageSendPermissionResult> groupPermissions) {
        Map<String, EnsureSingleConversationRequest> privateByConv = new LinkedHashMap<>();
        Set<String> checkConvIds = new LinkedHashSet<>();
        for (RunBatch batch : batches) {
            if (!batch.storageMsgList.isEmpty() && batch.seqRange != null) {
                EventCtx sample = batch.storageMsgList.get(0);
                if (sample.msg().getChatType() == ChatType.PRIVATE) {
                    String convId = sample.convId();
                    long triggerSeq = batch.seqRange.endSeq();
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
        return viewReadyCoordinator.ensureSingleConversationsAndLoadTokens(
                checkConvIds, privateByConv, conversationService);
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

    private GroupMessageSendPermissionResult requireGroupPermission(
            Map<String, GroupMessageSendPermissionResult> permissions,
            String groupId) {
        GroupMessageSendPermissionResult result = permissions.get(groupId);
        if (result == null || result.getGroupType() == null) {
            throw new IllegalStateException("Missing validated group send context: " + groupId);
        }
        return result;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private record IndexedMessage(
            int originalIndex,
            Message message) {
    }

    private record IngressEntry(
            String inboxKey,
            String payloadFingerprint,
            String conversationId,
            MessageRouteDecision decision,
            Message message,
            int firstOriginalIndex) {
    }

    private record DeterministicFailure(
            int originalIndex,
            String reason,
            IngressSendRejectionNotifier.RejectedGroupSend rejectedSend) {
        private DeterministicFailure(int originalIndex, String reason) {
            this(originalIndex, reason, null);
        }

        BatchMessageProcessingException toException() {
            return BatchMessageProcessingException.nonRetryable(originalIndex, reason);
        }
    }

    private record PreparedBatch(
            List<IngressEntry> uniqueEntries,
            DeterministicFailure earliestFailure) {
    }

    private record ClaimOutcome(
            List<IngressEntry> acquiredEntries,
            DeterministicFailure conflictFailure) {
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

    private record SeqRange(
            long beginSeq,
            long endSeq) {
    }

    private static final class RunBatch {
        final List<EventCtx> group;
        final List<EventCtx> storageMsgList;
        final List<EventCtx> storageNotificationList;
        final List<EventCtx> transientList;
        SeqRange seqRange;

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
