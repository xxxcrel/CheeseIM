package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.event.GroupFanoutEvent;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.event.HistoryEvent;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionDecision;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionResult;
import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.queue.annotation.QueueListener;
import com.cheeseocean.im.common.core.queue.BatchMessageProcessingException;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.store.idempotency.ingress.IngressMessageInboxStore;
import com.cheeseocean.im.common.core.util.ConversationIdUtil;
import com.cheeseocean.im.common.core.util.IdGenerator;
import com.cheeseocean.im.postmaster.sender.HistoryEventProducer;
import com.cheeseocean.im.postmaster.sender.MessageProducer;
import com.cheeseocean.im.postmaster.service.ConversationSeqService;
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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * {@code INGRESS} 队列批量消费者，负责群权限聚合、定序、发布历史与投递事件。
 *
 * @author xxxcrel
 */
@Component
public class IngressEventListener {

    private static final Logger log = CommonLoggers.POSTMASTER;
    private static final long DEFAULT_MONGO_MAPPING_SKIP_WINDOW_MS = 300_000L;
    private static final long FUTURE_CLOCK_SKEW_TOLERANCE_MS = 60_000L;
    private static final long MAX_INBOX_LEASE_WAIT_MS = 5_000L;

    private final MessageProducer messageProducer;
    private final HistoryEventProducer historyEventProducer;
    private final GroupMembershipFacade groupMembershipFacade;
    private final ConversationSeqService conversationSeqService;
    private final MessagePolicyEngine messagePolicyEngine;
    private final GroupFanoutPlanner groupFanoutPlanner;
    private final ConversationStateStore conversationStateStore;
    private final UserMaxSeqPersistenceWriter userMaxSeqPersistenceWriter;
    private final IngressMessageInboxStore ingressMessageInboxStore;
    private final MessageHistoryRepository messageHistoryRepository;
    private final SuperGroupSeqNudgeService superGroupSeqNudgeService;
    private final boolean crossConversationBatchEnabled;
    private final long mongoMappingSkipWindowMs;
    @DubboReference(check = false, retries = 0)
    private ConversationService conversationService;

    @Autowired
    public IngressEventListener(
            MessageProducer messageProducer,
            HistoryEventProducer historyEventProducer,
            GroupMembershipFacade groupMembershipFacade,
            ConversationSeqService conversationSeqService,
            MessagePolicyEngine messagePolicyEngine,
            GroupFanoutPlanner groupFanoutPlanner,
            ConversationStateStore conversationStateStore,
            UserMaxSeqPersistenceWriter userMaxSeqPersistenceWriter,
            IngressMessageInboxStore ingressMessageInboxStore,
            MessageHistoryRepository messageHistoryRepository,
            ObjectProvider<SuperGroupSeqNudgeService> superGroupSeqNudgeServiceProvider,
            @Value("${cheeseim.postmaster.ingress.cross-conversation-batch-enabled:true}")
            boolean crossConversationBatchEnabled,
            @Value("${cheeseim.postmaster.ingress.mongo-mapping-skip-window-ms:300000}")
            long mongoMappingSkipWindowMs) {
        this(messageProducer, historyEventProducer, groupMembershipFacade, conversationSeqService,
                messagePolicyEngine, groupFanoutPlanner, conversationStateStore, userMaxSeqPersistenceWriter,
                ingressMessageInboxStore, messageHistoryRepository,
                superGroupSeqNudgeServiceProvider == null ? null : superGroupSeqNudgeServiceProvider.getIfAvailable(),
                crossConversationBatchEnabled, mongoMappingSkipWindowMs);
    }

    public IngressEventListener(
            MessageProducer messageProducer,
            HistoryEventProducer historyEventProducer,
            GroupMembershipFacade groupMembershipFacade,
            ConversationSeqService conversationSeqService,
            MessagePolicyEngine messagePolicyEngine,
            GroupFanoutPlanner groupFanoutPlanner,
            ConversationStateStore conversationStateStore,
            UserMaxSeqPersistenceWriter userMaxSeqPersistenceWriter,
            IngressMessageInboxStore ingressMessageInboxStore,
            MessageHistoryRepository messageHistoryRepository,
            boolean crossConversationBatchEnabled,
            long mongoMappingSkipWindowMs) {
        this(messageProducer, historyEventProducer, groupMembershipFacade, conversationSeqService,
                messagePolicyEngine, groupFanoutPlanner, conversationStateStore, userMaxSeqPersistenceWriter,
                ingressMessageInboxStore, messageHistoryRepository, (SuperGroupSeqNudgeService) null,
                crossConversationBatchEnabled, mongoMappingSkipWindowMs);
    }

    private IngressEventListener(
            MessageProducer messageProducer,
            HistoryEventProducer historyEventProducer,
            GroupMembershipFacade groupMembershipFacade,
            ConversationSeqService conversationSeqService,
            MessagePolicyEngine messagePolicyEngine,
            GroupFanoutPlanner groupFanoutPlanner,
            ConversationStateStore conversationStateStore,
            UserMaxSeqPersistenceWriter userMaxSeqPersistenceWriter,
            IngressMessageInboxStore ingressMessageInboxStore,
            MessageHistoryRepository messageHistoryRepository,
            SuperGroupSeqNudgeService superGroupSeqNudgeService,
            boolean crossConversationBatchEnabled,
            long mongoMappingSkipWindowMs) {
        this.messageProducer = messageProducer;
        this.historyEventProducer = historyEventProducer;
        this.groupMembershipFacade = groupMembershipFacade;
        this.conversationSeqService = conversationSeqService;
        this.messagePolicyEngine = messagePolicyEngine;
        this.groupFanoutPlanner = groupFanoutPlanner;
        this.conversationStateStore = conversationStateStore;
        this.userMaxSeqPersistenceWriter = userMaxSeqPersistenceWriter;
        this.ingressMessageInboxStore = ingressMessageInboxStore;
        this.messageHistoryRepository = messageHistoryRepository;
        this.superGroupSeqNudgeService = superGroupSeqNudgeService;
        this.crossConversationBatchEnabled = crossConversationBatchEnabled;
        this.mongoMappingSkipWindowMs = Math.max(0L, mongoMappingSkipWindowMs);
    }

    public IngressEventListener(
            MessageProducer messageProducer,
            HistoryEventProducer historyEventProducer,
            GroupMembershipFacade groupMembershipFacade,
            ConversationSeqService conversationSeqService,
            MessagePolicyEngine messagePolicyEngine,
            GroupFanoutPlanner groupFanoutPlanner,
            ConversationStateStore conversationStateStore,
            UserMaxSeqPersistenceWriter userMaxSeqPersistenceWriter,
            IngressMessageInboxStore ingressMessageInboxStore,
            MessageHistoryRepository messageHistoryRepository) {
        this(messageProducer, historyEventProducer, groupMembershipFacade,
                conversationSeqService, messagePolicyEngine, groupFanoutPlanner,
                conversationStateStore, userMaxSeqPersistenceWriter, ingressMessageInboxStore,
                messageHistoryRepository, false, DEFAULT_MONGO_MAPPING_SKIP_WINDOW_MS);
    }

    public IngressEventListener(
            MessageProducer messageProducer,
            HistoryEventProducer historyEventProducer,
            GroupMembershipFacade groupMembershipFacade,
            ConversationSeqService conversationSeqService,
            MessagePolicyEngine messagePolicyEngine,
            GroupFanoutPlanner groupFanoutPlanner,
            ConversationStateStore conversationStateStore,
            UserMaxSeqPersistenceWriter userMaxSeqPersistenceWriter,
            IngressMessageInboxStore ingressMessageInboxStore) {
        this(messageProducer, historyEventProducer, groupMembershipFacade,
                conversationSeqService, messagePolicyEngine, groupFanoutPlanner,
                conversationStateStore, userMaxSeqPersistenceWriter, ingressMessageInboxStore, null);
    }

    // 包级可见，供测试注入 ConversationService（生产路径由 @DubboReference 注入字段）
    IngressEventListener(MessageProducer messageProducer,
            HistoryEventProducer historyEventProducer,
            GroupMembershipFacade groupMembershipFacade,
            ConversationSeqService conversationSeqService,
            MessagePolicyEngine messagePolicyEngine,
            GroupFanoutPlanner groupFanoutPlanner,
            IngressMessageInboxStore ingressMessageInboxStore,
            ConversationService conversationService) {
        this(messageProducer, historyEventProducer, groupMembershipFacade,
                conversationSeqService, messagePolicyEngine, groupFanoutPlanner, null, null,
                ingressMessageInboxStore, null);
        this.conversationService = conversationService;
    }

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
    // 同一个 queue key 可能包含单聊、不同接收方的通知及群通知，需逐条计算 canonical 身份。
    void handle(List<Message> msgs) {
        if (msgs == null || msgs.isEmpty()) return;

        // 普通消息 READ_RECEIPT 已废弃；已读只能走 typed CHAT_READ。
        java.util.IdentityHashMap<Message, Integer> originalIndexByMessage = new java.util.IdentityHashMap<>(msgs.size());
        List<Message> acceptedMessages = new ArrayList<>(msgs.size());
        for (int i = 0; i < msgs.size(); i++) {
            Message msg = msgs.get(i);
            if (msg != null && msg.getContentType() != ContentType.READ_RECEIPT) {
                originalIndexByMessage.put(msg, i);
                acceptedMessages.add(msg);
            }
        }
        if (acceptedMessages.size() != msgs.size()) {
            log.warn("Discarded legacy READ_RECEIPT ingress messages, discarded={}",
                    msgs.size() - acceptedMessages.size());
        }
        if (acceptedMessages.isEmpty()) {
            return;
        }

        Map<String, Message> uniqueMessages;
        try {
            uniqueMessages = uniqueMessages(acceptedMessages, originalIndexByMessage);
        } catch (BatchMessageProcessingException invalidRecord) {
            int failedOrigIdx = invalidRecord.getFailedIndex();
            if (failedOrigIdx > 0) {
                // 先将前序健康记录处理完毕，再抛精准索引异常，防止 Spring Kafka 误提交未处理的前序 offset。
                handle(msgs.subList(0, failedOrigIdx));
            }
            throw invalidRecord;
        }
        String ownerToken = IdGenerator.generateUUID();
        List<IngressMessageInboxStore.Claim> claims = acquireClaims(uniqueMessages, ownerToken);
        Map<String, IngressMessageInboxStore.Claim> claimByKey = claims.stream()
                .collect(Collectors.toMap(
                        IngressMessageInboxStore.Claim::key,
                        claim -> claim,
                        (left, right) -> left,
                        LinkedHashMap::new));
        List<Message> processingMessages = uniqueMessages.entrySet().stream()
                .filter(entry -> claimByKey.get(entry.getKey()).status()
                        == IngressMessageInboxStore.ClaimStatus.ACQUIRED)
                .map(Map.Entry::getValue)
                .toList();
        if (processingMessages.isEmpty()) {
            return;
        }
        List<String> pendingKeys = new ArrayList<>(processingMessages.stream()
                .map(this::inboxKey)
                .toList());
        try {
            Map<String, GroupMessageSendPermissionResult> groupPermissions =
                    validateGroupSendPermissions(processingMessages, originalIndexByMessage);
            handleClaimed(processingMessages, claimByKey, groupPermissions, ownerToken, pendingKeys);
        } catch (BatchMessageProcessingException deniedRecord) {
            try {
                ingressMessageInboxStore.releaseBatch(pendingKeys, ownerToken);
            } catch (RuntimeException releaseFailure) {
                deniedRecord.addSuppressed(releaseFailure);
            }
            int failedOrigIdx = deniedRecord.getFailedIndex();
            if (failedOrigIdx > 0) {
                // 权限拒绝位于批次中部时，先完整处理前序健康消息再向容器上报精准失败下标。
                handle(msgs.subList(0, failedOrigIdx));
            }
            throw deniedRecord;
        } catch (RuntimeException exception) {
            try {
                ingressMessageInboxStore.releaseBatch(pendingKeys, ownerToken);
            } catch (RuntimeException releaseFailure) {
                exception.addSuppressed(releaseFailure);
            }
            throw exception;
        }
    }

    private void handleClaimed(
            List<Message> acceptedMessages,
            Map<String, IngressMessageInboxStore.Claim> claimByKey,
            Map<String, GroupMessageSendPermissionResult> groupPermissions,
            String ownerToken,
            List<String> pendingKeys) {
        Map<String, List<List<EventCtx>>> groups = new LinkedHashMap<>();
        for (Message msg : acceptedMessages) {
            MessageRouteDecision d = messagePolicyEngine.decide(msg);
            String convId = d.notification()
                    ? ConversationIdUtil.buildNotificationConversationId(msg)
                    : ConversationIdUtil.buildConversationId(msg);
            String key = inboxKey(msg);
            IngressMessageInboxStore.Claim claim = claimByKey.get(key);
            // PRIVATE + notification flag 与纯 NOTIFICATION 即使同属 n:，也不能互相决定创建/状态语义。
            ExecutionKey executionKey = new ExecutionKey(convId, msg.getChatType(), d.notification());
            List<List<EventCtx>> runs = groups.computeIfAbsent(convId, ignored -> new ArrayList<>());
            List<EventCtx> lastRun = runs.isEmpty() ? null : runs.get(runs.size() - 1);
            // 同 canonical 下只合并连续相同语义，避免 A/B/A 语义交错被重排为 A/A/B。
            if (lastRun == null || !executionKey.equals(executionKey(lastRun.get(0)))) {
                lastRun = new ArrayList<>();
                runs.add(lastRun);
            }
            lastRun.add(new EventCtx(msg, convId, d, key, claim.assignedSeq()));
        }
        List<List<EventCtx>> runs = groups.values().stream().flatMap(List::stream).toList();
        // 仅对超过新鲜窗口（或无 sendTime）的消息回查已落盘 Mongo 映射，避免新消息无条件触发 Mongo 读。
        Map<String, MessageIdMapping> prefetchedMappings = prefetchPersistedMappings(runs);
        if (crossConversationBatchEnabled && runs.size() > 1) {
            handleRunsCrossConversation(runs, groupPermissions, ownerToken, pendingKeys, prefetchedMappings);
            return;
        }
        for (List<EventCtx> group : runs) {
            List<EventCtx> storageList = new ArrayList<>();
            List<EventCtx> transientList = new ArrayList<>();
            for (EventCtx ctx : group) {
                (ctx.decision().persistHistory() ? storageList : transientList).add(ctx);
            }
            handleMessage(storageList, transientList, groupPermissions, ownerToken, prefetchedMappings);
            List<String> completedKeys = group.stream().map(EventCtx::inboxKey).toList();
            // 本组全部副作用 ACK 后完成；后续组失败只释放尚未完成的消息。
            ingressMessageInboxStore.completeBatch(completedKeys, ownerToken);
            pendingKeys.removeAll(completedKeys);
        }
    }

    /**
     * 跨会话五段式整批管线：将整批多会话的 seq 分配、inbox 绑定、HISTORY 发布、热水位推进、
     * DELIVERY/GROUP_FANOUT 发布与 completeBatch 合并为批次 I/O，严守 R06/R07/R08 不变量。
     */
    private void handleRunsCrossConversation(
            List<List<EventCtx>> runs,
            Map<String, GroupMessageSendPermissionResult> groupPermissions,
            String ownerToken,
            List<String> pendingKeys,
            Map<String, MessageIdMapping> prefetchedMappings) {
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

        // Stage 2: 整批聚合 seq 分配与一次 bindSequences
        bindStableSeqsAcrossRuns(batches, ownerToken, prefetchedMappings);

        // Stage 3: 整批 HISTORY 优先发布并取得 broker ACK（严格先于水位与投递暴露）
        List<KeyedMessage<HistoryEvent>> allHistoryEvents = new ArrayList<>();
        for (RunBatch batch : batches) {
            addHistoryEvent(allHistoryEvents, batch.storageMsgList, batch.seqBatch);
            addHistoryEvent(allHistoryEvents, batch.storageNotificationList, batch.notificationSeqBatch);
        }
        historyEventProducer.publishBatch(allHistoryEvents);

        // Stage 4: 整批热水位推进、会话最大 seq 批写与冷会话创建
        List<ConversationStateStore.UserMaxSeqAdvance> userAdvances = new ArrayList<>();
        Map<UserConvKey, PendingUserAdvance> mergedUserAdvances = new LinkedHashMap<>();
        Map<String, Long> convMaxSeqs = new LinkedHashMap<>();
        for (RunBatch batch : batches) {
            if (batch.storageMsgList.isEmpty() || batch.seqBatch == null) {
                continue;
            }
            EventCtx msgSample = batch.storageMsgList.get(0);
            long currentMaxSeq = batch.seqBatch.endSeq();
            collectDirectUserState(batch.storageMsgList, batch.seqBatch.beginSeq(), currentMaxSeq, mergedUserAdvances);
            convMaxSeqs.merge(msgSample.convId(), currentMaxSeq, Math::max);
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
                        sortedUnread.size(),
                        pending.minBatchSeq,
                        sortedUnread));
            }
            conversationStateStore.advanceUserMaxSeqBatch(userAdvances);
            for (ConversationStateStore.UserMaxSeqAdvance advance : userAdvances) {
                userMaxSeqPersistenceWriter.enqueue(advance.userId(), advance.conversationId(), advance.maxSeq());
            }
        }
        if (conversationStateStore != null && !convMaxSeqs.isEmpty()) {
            conversationStateStore.setConversationMaxSeqBatch(convMaxSeqs);
        }
        for (RunBatch batch : batches) {
            if (batch.storageMsgList.isEmpty() || batch.seqBatch == null) {
                continue;
            }
            EventCtx msgSample = batch.storageMsgList.get(0);
            createConversationIfNeeded(
                    msgSample.msg(),
                    msgSample.convId(),
                    batch.seqBatch.newConversation(),
                    groupPermissions);
        }

        // Stage 5: 整批瞬时消息、单聊/通知 DELIVERY 与 GROUP_FANOUT 发布，完成后一次 completeBatch
        List<KeyedMessage<Message>> allDeliveries = new ArrayList<>();
        List<KeyedMessage<GroupFanoutEvent>> allFanoutJobs = new ArrayList<>();
        List<String> allCompletedKeys = new ArrayList<>();
        for (RunBatch batch : batches) {
            for (EventCtx ctx : batch.transientList) {
                if (ctx.decision().sendDelivery()) {
                    allDeliveries.add(new KeyedMessage<>(ctx.convId(), ctx.msg()));
                }
            }
            Map<String, List<Message>> groupDeliveries = new LinkedHashMap<>();
            List<EventCtx> orderedStorage = new ArrayList<>(
                    batch.storageMsgList.size() + batch.storageNotificationList.size());
            orderedStorage.addAll(batch.storageMsgList);
            orderedStorage.addAll(batch.storageNotificationList);
            for (EventCtx p : orderedStorage) {
                if (!p.decision().sendDelivery()) {
                    continue;
                }
                if (p.msg().getChatType() == ChatType.GROUP) {
                    String groupId = p.msg().getGroupId();
                    groupDeliveries.computeIfAbsent(groupId == null ? "" : groupId,
                            ignored -> new ArrayList<>()).add(p.msg());
                } else {
                    allDeliveries.add(new KeyedMessage<>(p.convId(), p.msg()));
                }
            }
            boolean createGroupConversation = (batch.seqBatch != null && batch.seqBatch.newConversation())
                    || (batch.notificationSeqBatch != null && batch.notificationSeqBatch.newConversation());
            groupDeliveries.forEach((groupId, messages) -> {
                GroupMessageSendPermissionResult permission = requireGroupPermission(groupPermissions, groupId);
                collectGroupFanoutJobs(
                        allFanoutJobs,
                        groupId,
                        orderedStorage.get(0).convId(),
                        messages,
                        permission.getGroupType(),
                        permission.getMembershipVersion(),
                        createGroupConversation);
            });
            for (EventCtx ctx : batch.group) {
                allCompletedKeys.add(ctx.inboxKey());
            }
        }
        messageProducer.publishBatch(allDeliveries);
        messageProducer.publishGroupFanoutBatch(allFanoutJobs);
        ingressMessageInboxStore.completeBatch(allCompletedKeys, ownerToken);
        pendingKeys.removeAll(allCompletedKeys);
    }

    private void bindStableSeqsAcrossRuns(
            List<RunBatch> batches,
            String ownerToken,
            Map<String, MessageIdMapping> prefetchedMappings) {
        Map<String, Integer> countByConv = new LinkedHashMap<>();
        List<EventCtx> allMissing = new ArrayList<>();
        List<EventCtx> allRecovered = new ArrayList<>();
        List<EventCtx> allUnpersisted = new ArrayList<>();
        for (RunBatch batch : batches) {
            collectMissingForSeq(batch.storageMsgList, prefetchedMappings, countByConv, allMissing, allRecovered, allUnpersisted);
            collectMissingForSeq(batch.storageNotificationList, prefetchedMappings, countByConv, allMissing, allRecovered, allUnpersisted);
        }
        if (!allMissing.isEmpty()) {
            Map<String, ConversationSeqService.SeqBatch> batchAllocated =
                    countByConv.size() > 1 ? conversationSeqService.allocateBatch(countByConv) : Map.of();
            Map<String, Long> nextSeqByConv = new LinkedHashMap<>(countByConv.size());
            for (Map.Entry<String, Integer> entry : countByConv.entrySet()) {
                String convId = entry.getKey();
                ConversationSeqService.SeqBatch allocated =
                        batchAllocated != null ? batchAllocated.get(convId) : null;
                if (allocated == null) {
                    allocated = conversationSeqService.allocateBatch(convId, entry.getValue());
                }
                nextSeqByConv.put(convId, allocated.range().startInclusive());
            }
            List<IngressMessageInboxStore.SequenceBinding> bindings = new ArrayList<>(allMissing.size());
            for (EventCtx ctx : allRecovered) {
                MessageIdMapping mapping = prefetchedMappings.get(ctx.msg().getServerMsgId());
                bindings.add(new IngressMessageInboxStore.SequenceBinding(ctx.inboxKey(), mapping.getSeq()));
            }
            for (EventCtx ctx : allUnpersisted) {
                long proposedSeq = nextSeqByConv.get(ctx.convId());
                nextSeqByConv.put(ctx.convId(), proposedSeq + 1L);
                bindings.add(new IngressMessageInboxStore.SequenceBinding(ctx.inboxKey(), proposedSeq));
            }
            Map<String, Long> stableSequences = ingressMessageInboxStore.bindSequences(bindings, ownerToken);
            for (EventCtx ctx : allMissing) {
                Long stableSeq = stableSequences.get(ctx.inboxKey());
                if (stableSeq == null || stableSeq <= 0L) {
                    throw new IllegalStateException("Ingress inbox did not return stable seq");
                }
                ctx.msg().setSeq(stableSeq);
            }
        }
        for (RunBatch batch : batches) {
            if (!batch.storageMsgList.isEmpty()) {
                batch.seqBatch = finalizeSeqAssignment(batch.storageMsgList);
            }
            if (!batch.storageNotificationList.isEmpty()) {
                batch.notificationSeqBatch = finalizeSeqAssignment(batch.storageNotificationList);
            }
        }
    }

    private void collectMissingForSeq(
            List<EventCtx> messages,
            Map<String, MessageIdMapping> prefetchedMappings,
            Map<String, Integer> countByConv,
            List<EventCtx> allMissing,
            List<EventCtx> allRecovered,
            List<EventCtx> allUnpersisted) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        for (EventCtx ctx : messages) {
            if (ctx.assignedSeq() > 0L) {
                ctx.msg().setSeq(ctx.assignedSeq());
                continue;
            }
            allMissing.add(ctx);
            MessageIdMapping mapping = prefetchedMappings == null ? null : prefetchedMappings.get(ctx.msg().getServerMsgId());
            if (mapping != null
                    && mapping.getSeq() != null
                    && mapping.getSeq() > 0L
                    && ctx.convId().equals(mapping.getConversationId())) {
                allRecovered.add(ctx);
            } else {
                allUnpersisted.add(ctx);
                countByConv.merge(ctx.convId(), 1, Integer::sum);
            }
        }
    }

    private SeqAssignmentResult finalizeSeqAssignment(List<EventCtx> messages) {
        messages.sort(Comparator.comparingLong(ctx -> ctx.msg().getSeq()));
        long beginSeq = messages.stream().mapToLong(ctx -> ctx.msg().getSeq()).min().orElseThrow();
        long endSeq = messages.stream().mapToLong(ctx -> ctx.msg().getSeq()).max().orElseThrow();
        long lastMaxSeq = Math.max(0L, beginSeq - 1L);
        boolean newConversation = messages.stream().anyMatch(ctx -> ctx.msg().getSeq() == 1L);
        return new SeqAssignmentResult(beginSeq, endSeq, lastMaxSeq, newConversation);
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

    private void handleMessage(
            List<EventCtx> storageList,
            List<EventCtx> transientList,
            Map<String, GroupMessageSendPermissionResult> groupPermissions,
            String ownerToken,
            Map<String, MessageIdMapping> prefetchedMappings) {
        if (storageList.isEmpty() && transientList.isEmpty()) return;

        // 持久化消息：单聊、群聊、需保存的通知消息（群公告、拍一拍、群成员加入等）
        List<EventCtx> storageMsgList          = new ArrayList<>();
        List<EventCtx> storageNotificationList = new ArrayList<>();
        for (EventCtx storageMsg : storageList) {
            (storageMsg.decision().notification() ? storageNotificationList : storageMsgList).add(storageMsg);
        }

        SeqAssignmentResult seqBatch             = null;
        SeqAssignmentResult notificationSeqBatch = null;

        // 1. 绑定稳定 seq（优先复用 Redis inbox 租约或已落盘 Mongo 映射，避免 inbox 过期重放重复分配 seq）
        if (!storageMsgList.isEmpty()) {
            seqBatch = bindStableSeqs(storageMsgList, ownerToken, prefetchedMappings);
        }
        if (!storageNotificationList.isEmpty()) {
            notificationSeqBatch = bindStableSeqs(storageNotificationList, ownerToken, prefetchedMappings);
        }

        // 2. 持久化事件先进入 HISTORY 队列并取得 broker ACK，再暴露水位/未读与在线投递，
        // 避免 HISTORY 发布失败时客户端提前看到不可查的 maxSeq 或收到无法落库的消息。
        publishHistoryEvents(storageMsgList, seqBatch, storageNotificationList, notificationSeqBatch);

        // 3. 更新会话热水位、精确未读与首次会话视图
        if (!storageMsgList.isEmpty() && seqBatch != null) {
            EventCtx msgSample = storageMsgList.get(0);
            long currentMaxSeq = seqBatch.endSeq();
            updateDirectUserState(storageMsgList, seqBatch.beginSeq(), currentMaxSeq);
            if (conversationStateStore != null) {
                conversationStateStore.setConversationMaxSeq(msgSample.convId(), currentMaxSeq);
            }
            createConversationIfNeeded(
                    msgSample.msg(),
                    msgSample.convId(),
                    seqBatch.newConversation(),
                    groupPermissions);
        }

        // 4. 瞬时消息与在线投递 / 群扩散在 HISTORY 受理后再发出
        pushTransient(transientList);

        // 在线投递与群扩散：单聊/通知按批次直发 DELIVERY；群聊复用预检权限并发布 GROUP_FANOUT 任务。
        List<KeyedMessage<Message>> directDeliveries = new ArrayList<>();
        Map<String, List<Message>> groupDeliveries = new LinkedHashMap<>();
        List<EventCtx> orderedStorage = new ArrayList<>(storageList.size());
        orderedStorage.addAll(storageMsgList);
        orderedStorage.addAll(storageNotificationList);
        for (EventCtx p : orderedStorage) {
            if (!p.decision().sendDelivery()) {
                continue;
            }
            if (p.msg().getChatType() == ChatType.GROUP) {
                String groupId = p.msg().getGroupId();
                groupDeliveries.computeIfAbsent(groupId == null ? "" : groupId,
                        ignored -> new ArrayList<>()).add(p.msg());
            } else {
                directDeliveries.add(new KeyedMessage<>(p.convId(), p.msg()));
            }
        }
        messageProducer.publishBatch(directDeliveries);
        boolean createGroupConversation = (seqBatch != null && seqBatch.newConversation())
                || (notificationSeqBatch != null && notificationSeqBatch.newConversation());
        groupDeliveries.forEach((groupId, messages) -> {
            GroupMessageSendPermissionResult permission =
                    requireGroupPermission(groupPermissions, groupId);
            publishGroupFanoutJob(
                    groupId,
                    orderedStorage.get(0).convId(),
                    messages,
                    permission.getGroupType(),
                    permission.getMembershipVersion(),
                    createGroupConversation);
        });
    }

    /**
     * 群消息扩散任务发布。
     *
     * <ul>
     *   <li>{@link GroupTypeEnum#NORMAL_GROUP}：发布紧凑任务，成员查询和切片由独立 worker 完成。</li>
     *   <li>{@link GroupTypeEnum#SUPER_GROUP}：读扩散——不投递，仅持久化即可，客户端按 seq 同步。</li>
     * </ul>
     *
     * <p>任务发布必须取得 broker ACK；成员依赖故障只重试 fanout consumer，不再占用 ingress。
     */
    private void publishGroupFanoutJob(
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
            // 读扩散：仅持久化并触发节流轻量水位提示，不进入 DELIVERY 写扩散队列。
            log.debug("Group messages sent in read-fanout mode (SUPER_GROUP): groupId={}, messages={}",
                    groupId, groupMessages.size());
            triggerSuperGroupNudge(groupId, conversationId, groupMessages, membershipVersion);
            return;
        }
        if (membershipVersion <= 0L) {
            throw new IllegalStateException(
                    "Group membership epoch baseline is unavailable: groupId=" + groupId);
        }
        for (List<Message> jobMessages : groupFanoutPlanner.partitionMessages(groupMessages)) {
            publishGroupFanoutJobChunk(
                    groupId,
                    conversationId,
                    jobMessages,
                    membershipVersion,
                    createConversation);
        }
    }

    private void publishGroupFanoutJobChunk(
            String groupId,
            String conversationId,
            List<Message> groupMessages,
            long membershipVersion,
            boolean createConversation) {
        GroupFanoutEvent event = buildGroupFanoutEvent(
                groupId, conversationId, groupMessages, membershipVersion, createConversation);
        messageProducer.publishGroupFanout(groupFanoutPlanner.fanoutKey(groupId), event);
    }

    private GroupFanoutEvent buildGroupFanoutEvent(
            String groupId,
            String conversationId,
            List<Message> groupMessages,
            long membershipVersion,
            boolean createConversation) {
        GroupFanoutEvent event = new GroupFanoutEvent();
        event.setJobId(groupFanoutJobId(groupId, groupMessages));
        event.setGroupId(groupId);
        event.setConversationId(conversationId);
        // newConversation 是首次分配时的瞬时结果；seq=1 是 inbox 重放后仍稳定的首会话事实。
        event.setCreateConversation(createConversation
                || groupMessages.stream().anyMatch(message -> message != null && message.getSeq() == 1L));
        event.setMembershipVersion(membershipVersion);
        event.setMessages(groupMessages);
        return event;
    }

    private void updateDirectUserState(List<EventCtx> messages, long minBatchSeq, long maxSeq) {
        if (conversationStateStore == null || userMaxSeqPersistenceWriter == null) return;
        Map<String, List<Long>> unreadSeqsByUser = new LinkedHashMap<>();
        for (EventCtx ctx : messages) {
            Message message = ctx.msg();
            if (message.getChatType() == ChatType.GROUP) continue;
            unreadSeqsByUser.computeIfAbsent(message.getSenderId(), ignored -> new ArrayList<>());
            if (message.getReceiverId() != null && !message.getReceiverId().equals(message.getSenderId())) {
                List<Long> receiverSeqs = unreadSeqsByUser.computeIfAbsent(
                        message.getReceiverId(), ignored -> new ArrayList<>());
                if (countsTowardUnread(message)) {
                    receiverSeqs.add(message.getSeq());
                }
            }
        }
        if (messages.isEmpty()) return;
        String conversationId = messages.get(0).convId();
        unreadSeqsByUser.forEach((userId, unreadSeqs) ->
                advanceUserState(userId, conversationId, maxSeq, minBatchSeq, unreadSeqs));
    }

    private boolean countsTowardUnread(Message message) {
        return message != null
                && (message.getOptions() == null || !Boolean.FALSE.equals(message.getOptions().getNeedUnreadCount()));
    }

    private void advanceUserState(
            String userId,
            String conversationId,
            long maxSeq,
            long minBatchSeq,
            List<Long> unreadSeqs) {
        if (conversationStateStore == null || userMaxSeqPersistenceWriter == null
                || userId == null || userId.isBlank()) return;
        conversationStateStore.advanceUserMaxSeq(userId, conversationId, maxSeq, minBatchSeq, unreadSeqs);
        userMaxSeqPersistenceWriter.enqueue(userId, conversationId, maxSeq);
    }

    // ── 共用私有方法 ──────────────────────────────────────────────────────────

    private void pushTransient(List<EventCtx> transientList) {
        List<KeyedMessage<Message>> deliveries = new ArrayList<>();
        for (EventCtx ctx : transientList) {
            if (!ctx.decision().sendDelivery()) continue;
            deliveries.add(new KeyedMessage<>(ctx.convId, ctx.msg()));
        }
        messageProducer.publishBatch(deliveries);
    }

    private SeqAssignmentResult bindStableSeqs(
            List<EventCtx> messages,
            String ownerToken,
            Map<String, MessageIdMapping> prefetchedMappings) {
        List<EventCtx> missing = messages.stream()
                .filter(ctx -> ctx.assignedSeq() <= 0L)
                .toList();
        ConversationSeqService.SeqBatch allocated = null;
        if (!missing.isEmpty()) {
            Map<String, MessageIdMapping> persistedMappings =
                    prefetchedMappings != null ? prefetchedMappings : findPersistedMappings(missing);
            List<EventCtx> recovered = new ArrayList<>();
            List<EventCtx> unpersisted = new ArrayList<>();
            for (EventCtx ctx : missing) {
                MessageIdMapping mapping = persistedMappings.get(ctx.msg().getServerMsgId());
                if (mapping != null
                        && mapping.getSeq() != null
                        && mapping.getSeq() > 0L
                        && ctx.convId().equals(mapping.getConversationId())) {
                    recovered.add(ctx);
                } else {
                    unpersisted.add(ctx);
                }
            }
            List<IngressMessageInboxStore.SequenceBinding> bindings = new ArrayList<>(missing.size());
            for (EventCtx ctx : recovered) {
                MessageIdMapping mapping = persistedMappings.get(ctx.msg().getServerMsgId());
                bindings.add(new IngressMessageInboxStore.SequenceBinding(ctx.inboxKey(), mapping.getSeq()));
            }
            if (!unpersisted.isEmpty()) {
                allocated = conversationSeqService.allocateBatch(unpersisted.get(0).convId(), unpersisted.size());
                long proposedSeq = allocated.range().startInclusive();
                for (EventCtx ctx : unpersisted) {
                    bindings.add(new IngressMessageInboxStore.SequenceBinding(ctx.inboxKey(), proposedSeq++));
                }
            }
            Map<String, Long> stableSequences = ingressMessageInboxStore.bindSequences(
                    bindings,
                    ownerToken);
            for (EventCtx ctx : missing) {
                Long stableSeq = stableSequences.get(ctx.inboxKey());
                if (stableSeq == null || stableSeq <= 0L) {
                    throw new IllegalStateException("Ingress inbox did not return stable seq");
                }
                ctx.msg().setSeq(stableSeq);
            }
        }
        for (EventCtx ctx : messages) {
            if (ctx.assignedSeq() > 0L) {
                ctx.msg().setSeq(ctx.assignedSeq());
            }
        }
        messages.sort(java.util.Comparator.comparingLong(ctx -> ctx.msg().getSeq()));
        long beginSeq = messages.stream().mapToLong(ctx -> ctx.msg().getSeq()).min().orElseThrow();
        long endSeq = messages.stream().mapToLong(ctx -> ctx.msg().getSeq()).max().orElseThrow();
        long lastMaxSeq = allocated == null ? Math.max(0L, beginSeq - 1L) : allocated.lastMaxSeq();
        boolean newConversation = messages.stream().anyMatch(ctx -> ctx.msg().getSeq() == 1L);
        return new SeqAssignmentResult(beginSeq, endSeq, lastMaxSeq, newConversation);
    }

    private Map<String, MessageIdMapping> prefetchPersistedMappings(List<List<EventCtx>> runs) {
        if (messageHistoryRepository == null || runs == null || runs.isEmpty()) {
            return Map.of();
        }
        long now = System.currentTimeMillis();
        List<String> serverMsgIds = new ArrayList<>();
        for (List<EventCtx> group : runs) {
            for (EventCtx ctx : group) {
                if (!ctx.decision().persistHistory() || ctx.assignedSeq() > 0L) {
                    continue;
                }
                if (!shouldCheckPersistedMapping(ctx.msg(), now)) {
                    continue;
                }
                String serverMsgId = ctx.msg().getServerMsgId();
                if (serverMsgId != null && !serverMsgId.isBlank()) {
                    serverMsgIds.add(serverMsgId);
                }
            }
        }
        if (serverMsgIds.isEmpty()) {
            return Map.of();
        }
        Map<String, MessageIdMapping> found = messageHistoryRepository.findMappingsByServerMessageIds(serverMsgIds);
        return found == null ? Map.of() : found;
    }

    /**
     * 新鲜消息（sendTime 处于 Redis inbox TTL 安全窗口内）无需无条件回查 Mongo 映射；
     * 无 sendTime 或超过跳过窗口的老消息仍回查 Mongo，兜底 inbox 过期后的精确 seq 恢复。
     */
    private boolean shouldCheckPersistedMapping(Message message, long nowMillis) {
        if (mongoMappingSkipWindowMs <= 0L || message == null) {
            return true;
        }
        Long sendTime = message.getSendTime();
        if (sendTime == null || sendTime <= 0L) {
            return true;
        }
        long ageMillis = nowMillis - sendTime;
        return ageMillis >= mongoMappingSkipWindowMs || ageMillis < -FUTURE_CLOCK_SKEW_TOLERANCE_MS;
    }

    private Map<String, MessageIdMapping> findPersistedMappings(List<EventCtx> missing) {
        if (messageHistoryRepository == null || missing.isEmpty()) {
            return Map.of();
        }
        List<String> serverMsgIds = missing.stream()
                .map(ctx -> ctx.msg().getServerMsgId())
                .filter(id -> id != null && !id.isBlank())
                .distinct()
                .toList();
        if (serverMsgIds.isEmpty()) {
            return Map.of();
        }
        Map<String, MessageIdMapping> found = messageHistoryRepository.findMappingsByServerMessageIds(serverMsgIds);
        return found == null ? Map.of() : found;
    }

    private Map<String, Message> uniqueMessages(
            List<Message> messages,
            java.util.IdentityHashMap<Message, Integer> originalIndexByMessage) {
        Map<String, Message> unique = new LinkedHashMap<>();
        Map<String, String> fingerprints = new LinkedHashMap<>();
        for (int i = 0; i < messages.size(); i++) {
            Message message = messages.get(i);
            int origIdx = originalIndexByMessage.getOrDefault(message, i);
            if (message.getServerMsgId() == null || message.getServerMsgId().isBlank()) {
                throw new BatchMessageProcessingException(origIdx, "Ingress message requires serverMsgId");
            }
            String key = inboxKey(message);
            String fingerprint = IngressMessageFingerprint.payload(message);
            String previous = fingerprints.putIfAbsent(key, fingerprint);
            if (previous != null && !previous.equals(fingerprint)) {
                throw new BatchMessageProcessingException(
                        origIdx, "Duplicate serverMsgId carries conflicting ingress payload");
            }
            unique.putIfAbsent(key, message);
        }
        return unique;
    }

    private Map<String, GroupMessageSendPermissionResult> validateGroupSendPermissions(
            List<Message> messages,
            java.util.IdentityHashMap<Message, Integer> originalIndexByMessage) {
        Map<String, Map<String, Integer>> senderFirstIndexByGroup = new LinkedHashMap<>();
        for (int i = 0; i < messages.size(); i++) {
            Message message = messages.get(i);
            if (message.getChatType() != ChatType.GROUP) {
                continue;
            }
            int origIdx = originalIndexByMessage.getOrDefault(message, i);
            if (message.getGroupId() == null || message.getGroupId().isBlank()
                    || message.getSenderId() == null || message.getSenderId().isBlank()) {
                throw new BatchMessageProcessingException(origIdx, "Group ingress requires groupId and senderId");
            }
            senderFirstIndexByGroup
                    .computeIfAbsent(message.getGroupId(), ignored -> new LinkedHashMap<>())
                    .putIfAbsent(message.getSenderId(), origIdx);
        }
        Map<String, GroupMessageSendPermissionResult> results = new LinkedHashMap<>();
        int earliestDeniedIdx = Integer.MAX_VALUE;
        String earliestDeniedReason = null;
        for (Map.Entry<String, Map<String, Integer>> groupEntry : senderFirstIndexByGroup.entrySet()) {
            String groupId = groupEntry.getKey();
            Map<String, Integer> senderIndices = groupEntry.getValue();
            List<String> uniqueSenderIds = new ArrayList<>(senderIndices.keySet());
            GroupMessageSendPermissionResult result =
                    groupMembershipFacade.checkSendPermissions(groupId, uniqueSenderIds);
            if (result == null || result.getGroupType() == null) {
                throw new IllegalStateException("Group send permission provider returned incomplete result");
            }
            for (String senderId : uniqueSenderIds) {
                GroupMessageSendPermissionDecision decision = result.decisionFor(senderId);
                if (decision == null || !decision.isAllowed()) {
                    int failedIndex = senderIndices.getOrDefault(senderId, 0);
                    if (failedIndex < earliestDeniedIdx) {
                        earliestDeniedIdx = failedIndex;
                        earliestDeniedReason = "Group ingress sender is not allowed: groupId="
                                + groupId + ", senderId=" + senderId + ", permission="
                                + (decision == null ? "MISSING" : decision.permission().name());
                    }
                }
            }
            results.put(groupId, result);
        }
        if (earliestDeniedReason != null) {
            throw new BatchMessageProcessingException(earliestDeniedIdx, earliestDeniedReason);
        }
        return results;
    }

    private List<IngressMessageInboxStore.Claim> acquireClaims(
            Map<String, Message> messages,
            String ownerToken) {
        List<IngressMessageInboxStore.ClaimRequest> requests = messages.entrySet().stream()
                .map(entry -> new IngressMessageInboxStore.ClaimRequest(
                        entry.getKey(),
                        IngressMessageFingerprint.payload(entry.getValue())))
                .toList();
        List<String> requestedKeys = new ArrayList<>(messages.keySet());
        long deadlineMillis = System.currentTimeMillis() + MAX_INBOX_LEASE_WAIT_MS;
        try {
            while (true) {
                long now = System.currentTimeMillis();
                List<IngressMessageInboxStore.Claim> claims =
                        ingressMessageInboxStore.claimBatch(requests, ownerToken, now);
                if (claims == null || claims.size() != requests.size()) {
                    throw new IllegalStateException("Ingress inbox returned incomplete claim batch");
                }
                for (int i = 0; i < claims.size(); i++) {
                    IngressMessageInboxStore.Claim claim = claims.get(i);
                    if (claim == null || claim.status() == null || !requestedKeys.get(i).equals(claim.key())) {
                        throw new IllegalStateException("Ingress inbox returned mismatched claim identity");
                    }
                }
                if (claims.stream().anyMatch(claim ->
                        claim.status() == IngressMessageInboxStore.ClaimStatus.CONFLICT)) {
                    throw new IllegalStateException("Stable serverMsgId carries conflicting ingress payload");
                }
                long earliestLease = claims.stream()
                        .filter(claim -> claim.status() == IngressMessageInboxStore.ClaimStatus.IN_PROGRESS)
                        .mapToLong(IngressMessageInboxStore.Claim::leaseUntil)
                        .min()
                        .orElse(0L);
                if (earliestLease == 0L) {
                    return claims;
                }
                List<String> acquiredKeys = claims.stream()
                        .filter(claim -> claim.status() == IngressMessageInboxStore.ClaimStatus.ACQUIRED)
                        .map(IngressMessageInboxStore.Claim::key)
                        .toList();
                ingressMessageInboxStore.releaseBatch(acquiredKeys, ownerToken);
                long remainingBudget = deadlineMillis - System.currentTimeMillis();
                if (remainingBudget <= 0L) {
                    throw new IllegalStateException("Timed out waiting for ingress inbox lease");
                }
                waitForLease(Math.min(earliestLease - now, remainingBudget));
            }
        } catch (RuntimeException exception) {
            // claimBatch 可能部分取得租约后才失败/发现冲突；release 仅作用于当前 owner。
            try {
                ingressMessageInboxStore.releaseBatch(requestedKeys, ownerToken);
            } catch (RuntimeException releaseFailure) {
                exception.addSuppressed(releaseFailure);
            }
            throw exception;
        }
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
                IngressMessageFingerprint.serverMessageId(message.getServerMsgId()));
    }

    private void publishHistoryEvents(
            List<EventCtx> storageMsgList,
            SeqAssignmentResult seqBatch,
            List<EventCtx> storageNotificationList,
            SeqAssignmentResult notificationSeqBatch) {
        List<KeyedMessage<HistoryEvent>> batch = new ArrayList<>(2);
        addHistoryEvent(batch, storageMsgList, seqBatch);
        addHistoryEvent(batch, storageNotificationList, notificationSeqBatch);
        if (batch.isEmpty()) {
            return;
        }
        if (batch.size() == 1) {
            KeyedMessage<HistoryEvent> single = batch.get(0);
            historyEventProducer.publish(single.key(), single.payload());
            return;
        }
        historyEventProducer.publishBatch(batch);
    }

    private void addHistoryEvent(
            List<KeyedMessage<HistoryEvent>> target,
            List<EventCtx> ctxList,
            SeqAssignmentResult seqBatch) {
        if (ctxList == null || ctxList.isEmpty() || seqBatch == null) {
            return;
        }
        HistoryEvent historyEvent = new HistoryEvent();
        historyEvent.setConversationId(ctxList.get(0).convId());
        historyEvent.setLastMaxSeq(seqBatch.lastMaxSeq());
        historyEvent.setBeginSeq(seqBatch.beginSeq());
        historyEvent.setEndSeq(seqBatch.endSeq());
        historyEvent.setMessages(ctxList.stream().map(EventCtx::msg).collect(Collectors.toList()));
        target.add(new KeyedMessage<>(historyEvent.getConversationId(), historyEvent));
    }

    private void createConversationIfNeeded(
            Message sample,
            String conversationId,
            boolean newConversation,
            Map<String, GroupMessageSendPermissionResult> groupPermissions) {
        if (!newConversation) {
            return;
        }
        if (sample.getChatType() != null && sample.getChatType() == ChatType.GROUP) {
            GroupTypeEnum groupType = requireGroupPermission(
                    groupPermissions, sample.getGroupId()).getGroupType();
            if (groupType == GroupTypeEnum.SUPER_GROUP) {
                // 超级群走读扩散，不能在首条消息时枚举全量成员创建用户会话。
                return;
            }
            // 普通群成员枚举与首会话创建由 GROUP_FANOUT worker 完成，避免阻塞 ingress。
            return;
        }
        conversationService.createSingleChatConversation(
                sample.getSenderId(),
                sample.getReceiverId(),
                conversationId,
                sample.getChatType() == null ? 0 : sample.getChatType().getCode()
        );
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

    private String groupFanoutJobId(String groupId, List<Message> messages) {
        try {
            StringBuilder identity = new StringBuilder()
                    .append(groupId.length()).append(':').append(groupId);
            for (Message message : messages) {
                String serverMsgId = message == null ? "" : java.util.Objects.toString(message.getServerMsgId(), "");
                identity.append('|').append(serverMsgId.length()).append(':').append(serverMsgId);
            }
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(identity.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    /**
     * 路由决策结果与原始事件的绑定，避免对同一条消息重复调用 decide()
     */
    private record EventCtx(
            Message msg,
            String convId,
            MessageRouteDecision decision,
            String inboxKey,
            long assignedSeq) {
    }

    /** 节点内分组身份，不进入 wire；隔离不同会话和不同创建/状态更新语义。 */
    private record ExecutionKey(String conversationId, ChatType chatType, boolean notification) {
    }

    private record SeqAssignmentResult(
            long beginSeq,
            long endSeq,
            long lastMaxSeq,
            boolean newConversation) {
    }

    private record UserConvKey(String userId, String conversationId) {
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
