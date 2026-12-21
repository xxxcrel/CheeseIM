package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dto.conversation.EnsureSingleConversationRequest;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.event.GroupFanoutEvent;
import com.cheeseocean.im.common.api.event.HistoryEvent;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionDecision;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionResult;
import com.cheeseocean.im.common.core.cache.BoundedLocalCache;
import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.constants.TopicNames;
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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * {@code INGRESS} 队列批量消费者，负责群权限聚合、定序、发布历史与投递事件。
 *
 * @author xxxcrel
 */
@Component
public class IngressEventListener {

    private static final Logger log = CommonLoggers.POSTMASTER;
    /** 默认 0 表示始终在定序前批查持久映射，防止发送/入站缓存过期或 Redis 切主后带新鲜 sendTime 的重放重复定序。 */
    private static final long DEFAULT_MONGO_MAPPING_SKIP_WINDOW_MS = 0L;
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
    private static final long GROUP_PERMISSION_CACHE_TTL_MS = 3_000L;
    private static final int GROUP_PERMISSION_CACHE_MAX_ENTRIES = 50_000;

    private final BoundedLocalCache<String, CachedGroupSenderPermission> groupPermissionCache =
            new BoundedLocalCache<>(GROUP_PERMISSION_CACHE_MAX_ENTRIES);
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
            @Value("${cheeseim.postmaster.ingress.mongo-mapping-skip-window-ms:0}")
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
    // 同一个 queue key 可能包含单聊、不同接收方的通知及群通知，需逐条计算 canonical 身份；
    // 全程携带入口原始位置，确保前序全部完成或确认跳过后，才对外抛出确定性失败下标。
    void handle(List<Message> msgs) {
        if (msgs == null || msgs.isEmpty()) {
            return;
        }

        // 普通消息 READ_RECEIPT 已废弃；已读只能走 typed CHAT_READ。
        List<IndexedMessage> accepted = new ArrayList<>(msgs.size());
        int discardedLegacyReadReceipts = 0;
        for (int i = 0; i < msgs.size(); i++) {
            Message msg = msgs.get(i);
            if (msg == null) {
                continue;
            }
            if (msg.getContentType() == ContentType.READ_RECEIPT) {
                discardedLegacyReadReceipts++;
                continue;
            }
            accepted.add(new IndexedMessage(i, msg));
        }
        if (discardedLegacyReadReceipts > 0) {
            log.warn("Discarded legacy READ_RECEIPT ingress messages, discarded={}", discardedLegacyReadReceipts);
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
                int cutoff = earliestFailure.originalIndex();
                List<ClaimedIngressEntry> prefixEntries = new ArrayList<>(processingEntries.size());
                List<String> suffixKeys = new ArrayList<>();
                for (ClaimedIngressEntry entry : processingEntries) {
                    if (entry.firstOriginalIndex() < cutoff) {
                        prefixEntries.add(entry);
                    } else {
                        suffixKeys.add(entry.inboxKey());
                    }
                }
                if (!suffixKeys.isEmpty()) {
                    for (String key : suffixKeys) {
                        pendingKeys.remove(key);
                    }
                    ingressMessageInboxStore.releaseBatch(suffixKeys, ownerToken);
                }
                processingEntries = prefixEntries;
            }
            if (!processingEntries.isEmpty()) {
                PersistedIdentityOutcome persistedOutcome = reconcilePersistedIdentities(processingEntries);
                if (persistedOutcome.earliestFailure() != null) {
                    earliestFailure = earlierFailure(earliestFailure, persistedOutcome.earliestFailure());
                    int cutoff = earliestFailure.originalIndex();
                    List<ClaimedIngressEntry> prefixEntries = new ArrayList<>(processingEntries.size());
                    List<String> suffixKeys = new ArrayList<>();
                    for (ClaimedIngressEntry entry : processingEntries) {
                        if (entry.firstOriginalIndex() < cutoff) {
                            prefixEntries.add(entry);
                        } else {
                            suffixKeys.add(entry.inboxKey());
                        }
                    }
                    if (!suffixKeys.isEmpty()) {
                        for (String key : suffixKeys) {
                            pendingKeys.remove(key);
                        }
                        ingressMessageInboxStore.releaseBatch(suffixKeys, ownerToken);
                    }
                    processingEntries = prefixEntries;
                }
                if (!processingEntries.isEmpty()) {
                    long orchestrateStart = ImMetrics.startTimer();
                    handleClaimed(
                            processingEntries,
                            permissionOutcome.permissions(),
                            persistedOutcome.recoveredMappingsByInboxKey(),
                            ownerToken,
                            pendingKeys);
                    ImMetrics.messageStageLatency(
                            OpsConstants.STAGE_POSTMASTER_ORCHESTRATE, System.nanoTime() - orchestrateStart);
                }
            }
        } catch (RuntimeException exception) {
            if (!pendingKeys.isEmpty()) {
                try {
                    ingressMessageInboxStore.releaseBatch(new ArrayList<>(pendingKeys), ownerToken);
                } catch (RuntimeException releaseFailure) {
                    if (releaseFailure != exception) {
                        exception.addSuppressed(releaseFailure);
                    }
                }
            }
            throw exception;
        }
        if (earliestFailure != null) {
            throw earliestFailure.toException();
        }
    }

    private void handleClaimed(
            List<ClaimedIngressEntry> processingEntries,
            Map<String, GroupMessageSendPermissionResult> groupPermissions,
            Map<String, MessageIdMapping> prefetchedMappings,
            String ownerToken,
            Set<String> pendingKeys) {
        Map<String, List<List<EventCtx>>> groups = new LinkedHashMap<>();
        for (ClaimedIngressEntry entry : processingEntries) {
            Message msg = entry.message();
            MessageRouteDecision d = messagePolicyEngine.decide(msg);
            String convId = canonicalConversationId(msg, d);
            String key = entry.inboxKey();
            // PRIVATE + notification flag 与纯 NOTIFICATION 即使同属 n:，也不能互相决定创建/状态语义。
            ExecutionKey executionKey = new ExecutionKey(convId, msg.getChatType(), d.notification());
            List<List<EventCtx>> runs = groups.computeIfAbsent(convId, ignored -> new ArrayList<>());
            List<EventCtx> lastRun = runs.isEmpty() ? null : runs.get(runs.size() - 1);
            // 同 canonical 下只合并连续相同语义，避免 A/B/A 语义交错被重排为 A/A/B。
            if (lastRun == null || !executionKey.equals(executionKey(lastRun.get(0)))) {
                lastRun = new ArrayList<>();
                runs.add(lastRun);
            }
            lastRun.add(new EventCtx(msg, convId, d, key, entry.assignedSeq()));
        }
        List<List<EventCtx>> runs = groups.values().stream().flatMap(List::stream).toList();
        Map<String, MessageIdMapping> safeMappings = prefetchedMappings == null ? Map.of() : prefetchedMappings;
        if (crossConversationBatchEnabled && runs.size() > 1) {
            handleRuns(runs, groupPermissions, ownerToken, pendingKeys, safeMappings);
            return;
        }
        for (List<EventCtx> group : runs) {
            handleRuns(List.of(group), groupPermissions, ownerToken, pendingKeys, safeMappings);
        }
    }

    /**
     * 统一五段式批处理管线：将单组或跨会话整批的 seq 分配、inbox 绑定、HISTORY 发布、热水位推进、
     * DELIVERY/GROUP_FANOUT 发布与 completeBatch 收口至单一实现，严守 R06/R07/R08 不变量。
     */
    private void handleRuns(
            List<List<EventCtx>> runs,
            Map<String, GroupMessageSendPermissionResult> groupPermissions,
            String ownerToken,
            Set<String> pendingKeys,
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

        // Stage 2: 聚合 seq 分配与一次 bindSequences
        bindStableSeqsAcrossRuns(batches, ownerToken, prefetchedMappings);

        // 为群消息写入本次权威成员版本，供历史查询与超级群退群重入按成员区间精确过滤。
        stampGroupMembershipVersions(batches, groupPermissions);

        // Stage 3: HISTORY 优先发布并取得 broker ACK（严格先于水位与投递暴露）
        List<KeyedMessage<HistoryEvent>> allHistoryEvents = new ArrayList<>();
        for (RunBatch batch : batches) {
            addHistoryEvent(allHistoryEvents, batch.storageMsgList, batch.seqBatch);
            addHistoryEvent(allHistoryEvents, batch.storageNotificationList, batch.notificationSeqBatch);
        }
        if (allHistoryEvents.size() == 1) {
            KeyedMessage<HistoryEvent> single = allHistoryEvents.get(0);
            historyEventProducer.publish(single.key(), single.payload());
        } else if (!allHistoryEvents.isEmpty()) {
            historyEventProducer.publishBatch(allHistoryEvents);
        }

        // Stage 4a: 会话视图维护（严格位于 HISTORY 确认之后、热水位暴露与 DELIVERY/completeBatch 之前）
        Map<String, String> viewReadyTokens = ensureConversationsIfNeeded(batches, groupPermissions);

        // Stage 4b: 在取得 HISTORY broker ACK 后、暴露新水位之前登记在途承诺历史 seq，再推进用户与会话热水位
        List<ConversationStateStore.UserMaxSeqAdvance> userAdvances = new ArrayList<>();
        Map<UserConvKey, PendingUserAdvance> mergedUserAdvances = new LinkedHashMap<>();
        Map<String, ConversationStateStore.PublishedProgress> convPublished = new LinkedHashMap<>();
        Map<String, List<Long>> pendingHistorySeqsByConv = new LinkedHashMap<>();
        boolean hasVersionedGroupPublish = false;
        for (RunBatch batch : batches) {
            if (batch.storageMsgList.isEmpty() || batch.seqBatch == null) {
                continue;
            }
            EventCtx msgSample = batch.storageMsgList.get(0);
            List<Long> convPendingSeqs = pendingHistorySeqsByConv.computeIfAbsent(
                    msgSample.convId(), ignored -> new ArrayList<>());
            for (EventCtx ctx : batch.storageMsgList) {
                if (ctx.msg() != null && ctx.msg().getSeq() != null && ctx.msg().getSeq() > 0L) {
                    convPendingSeqs.add(ctx.msg().getSeq());
                }
            }
            long currentMaxSeq = batch.seqBatch.endSeq();
            long membershipVersion = msgSample.msg().getChatType() == ChatType.GROUP
                    ? Math.max(0L, msgSample.msg().getMembershipVersion())
                    : 0L;
            if (membershipVersion > 0L) {
                hasVersionedGroupPublish = true;
            }
            collectDirectUserState(batch.storageMsgList, batch.seqBatch.beginSeq(), currentMaxSeq, mergedUserAdvances);
            ConversationStateStore.PublishedProgress candidate =
                    new ConversationStateStore.PublishedProgress(currentMaxSeq, membershipVersion);
            convPublished.merge(msgSample.convId(), candidate, (left, right) -> {
                if (right.seq() > left.seq()) {
                    return right;
                }
                if (right.seq() == left.seq() && right.membershipVersion() > left.membershipVersion()) {
                    return right;
                }
                return left;
            });
        }
        registerPendingHistoryCommitments(pendingHistorySeqsByConv);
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
            if (runs.size() == 1) {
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

        // Stage 5: 瞬时消息、单聊/通知 DELIVERY 与 GROUP_FANOUT 发布，完成后一次 completeBatch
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
            groupDeliveries.forEach((groupId, messages) -> {
                GroupMessageSendPermissionResult permission = requireGroupPermission(groupPermissions, groupId);
                String groupConvId = orderedStorage.get(0).convId();
                boolean createGroupConversation = permission.getGroupType() == GroupTypeEnum.NORMAL_GROUP
                        && (permission.getMembershipVersion() <= 0L
                                || !ConversationStateStore.groupViewReadyValue(permission.getMembershipVersion())
                                        .equals(viewReadyTokens.get(groupConvId)));
                collectGroupFanoutJobs(
                        allFanoutJobs,
                        groupId,
                        groupConvId,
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
            long seqStart = ImMetrics.startTimer();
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
            ImMetrics.messageStageLatency(OpsConstants.STAGE_SEQ_ALLOCATE, System.nanoTime() - seqStart);
            List<IngressMessageInboxStore.SequenceBinding> bindings = new ArrayList<>(allMissing.size());
            for (EventCtx ctx : allRecovered) {
                MessageIdMapping mapping = prefetchedMappings.get(ctx.inboxKey());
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
            MessageIdMapping mapping = prefetchedMappings == null ? null : prefetchedMappings.get(ctx.inboxKey());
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
        return new SeqAssignmentResult(beginSeq, endSeq, lastMaxSeq);
    }

    private void stampGroupMembershipVersions(
            List<RunBatch> batches,
            Map<String, GroupMessageSendPermissionResult> groupPermissions) {
        if (batches == null || batches.isEmpty() || groupPermissions == null || groupPermissions.isEmpty()) {
            return;
        }
        for (RunBatch batch : batches) {
            stampGroupEventsMembershipVersions(batch.storageMsgList, groupPermissions);
            stampGroupEventsMembershipVersions(batch.storageNotificationList, groupPermissions);
        }
    }

    private void stampGroupEventsMembershipVersions(
            List<EventCtx> events,
            Map<String, GroupMessageSendPermissionResult> groupPermissions) {
        if (events == null || events.isEmpty()) {
            return;
        }
        for (EventCtx ctx : events) {
            if (ctx.msg().getChatType() != ChatType.GROUP) {
                continue;
            }
            String groupId = ctx.msg().getGroupId();
            if (groupId == null || groupId.isBlank()) {
                continue;
            }
            GroupMessageSendPermissionResult permission = groupPermissions.get(groupId);
            if (permission != null && permission.getMembershipVersion() > 0L) {
                ctx.msg().setMembershipVersion(permission.getMembershipVersion());
            }
        }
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
        event.setJobId(groupFanoutJobId(groupId, groupMessages));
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

    /**
     * 在分配 seq 之前，按 {@code serverMsgId} 与业务三元组 {@code (canonicalConversationId, senderId, clientMsgId)}
     * 批量预取已持久化映射并核对正文：一致则复原原 {@code serverMsgId}/时间戳/seq，不一致则作为确定性冲突隔离。
     */
    private PersistedIdentityOutcome reconcilePersistedIdentities(List<ClaimedIngressEntry> entries) {
        if (messageHistoryRepository == null || entries == null || entries.isEmpty()) {
            return new PersistedIdentityOutcome(Map.of(), null);
        }
        long now = System.currentTimeMillis();
        List<ClaimedIngressEntry> candidates = new ArrayList<>(entries.size());
        Map<String, String> convIdByInboxKey = new LinkedHashMap<>(entries.size());
        List<String> serverMsgIds = new ArrayList<>();
        for (ClaimedIngressEntry entry : entries) {
            Message msg = entry.message();
            MessageRouteDecision decision = messagePolicyEngine.decide(msg);
            if (!decision.persistHistory() || entry.assignedSeq() > 0L) {
                continue;
            }
            if (!shouldCheckPersistedMapping(msg, now)) {
                continue;
            }
            String convId = canonicalConversationId(msg, decision);
            convIdByInboxKey.put(entry.inboxKey(), convId);
            candidates.add(entry);
            String serverMsgId = msg.getServerMsgId();
            if (serverMsgId != null && !serverMsgId.isBlank()) {
                serverMsgIds.add(serverMsgId);
            }
        }
        if (candidates.isEmpty()) {
            return new PersistedIdentityOutcome(Map.of(), null);
        }

        Map<String, MessageIdMapping> byServerId = serverMsgIds.isEmpty()
                ? Map.of()
                : safeMap(messageHistoryRepository.findMappingsByServerMessageIds(serverMsgIds));

        List<MessageHistoryRepository.ClientMessageIdentity> unmatchedClientIds = new ArrayList<>();
        for (ClaimedIngressEntry entry : candidates) {
            Message msg = entry.message();
            String convId = convIdByInboxKey.get(entry.inboxKey());
            MessageIdMapping matched = msg.getServerMsgId() == null ? null : byServerId.get(msg.getServerMsgId());
            if (matched != null && matched.getSeq() != null && matched.getSeq() > 0L
                    && convId.equals(matched.getConversationId())) {
                continue;
            }
            if (msg.getSenderId() != null && !msg.getSenderId().isBlank()
                    && msg.getClientMsgId() != null && !msg.getClientMsgId().isBlank()) {
                unmatchedClientIds.add(new MessageHistoryRepository.ClientMessageIdentity(
                        convId, msg.getSenderId(), msg.getClientMsgId()));
            }
        }
        Map<MessageHistoryRepository.ClientMessageIdentity, MessageIdMapping> byClientIdentity =
                unmatchedClientIds.isEmpty()
                        ? Map.of()
                        : safeMap(messageHistoryRepository.findMappingsByClientIdentities(unmatchedClientIds));

        Map<String, MessageIdMapping> matchedByInboxKey = new LinkedHashMap<>();
        List<MessageHistoryRepository.ConversationSeqKey> slotKeys = new ArrayList<>();
        for (ClaimedIngressEntry entry : candidates) {
            Message msg = entry.message();
            String convId = convIdByInboxKey.get(entry.inboxKey());
            MessageIdMapping mapping = null;
            if (msg.getSenderId() != null && !msg.getSenderId().isBlank()
                    && msg.getClientMsgId() != null && !msg.getClientMsgId().isBlank()) {
                mapping = byClientIdentity.get(new MessageHistoryRepository.ClientMessageIdentity(
                        convId, msg.getSenderId(), msg.getClientMsgId()));
            }
            if (mapping == null && msg.getServerMsgId() != null) {
                mapping = byServerId.get(msg.getServerMsgId());
            }
            if (mapping != null && mapping.getSeq() != null && mapping.getSeq() > 0L
                    && convId.equals(mapping.getConversationId())) {
                matchedByInboxKey.put(entry.inboxKey(), mapping);
                slotKeys.add(new MessageHistoryRepository.ConversationSeqKey(convId, mapping.getSeq()));
            }
        }
        if (matchedByInboxKey.isEmpty()) {
            return new PersistedIdentityOutcome(Map.of(), null);
        }

        Map<MessageHistoryRepository.ConversationSeqKey, MessageSlot> slotsByKey =
                safeMap(messageHistoryRepository.findSlotsBatch(slotKeys));
        Map<String, MessageIdMapping> validRecovered = new LinkedHashMap<>(matchedByInboxKey.size());
        DeterministicFailure earliestConflict = null;
        for (ClaimedIngressEntry entry : candidates) {
            MessageIdMapping mapping = matchedByInboxKey.get(entry.inboxKey());
            if (mapping == null) {
                continue;
            }
            Message msg = entry.message();
            String convId = convIdByInboxKey.get(entry.inboxKey());
            MessageSlot persistedSlot = slotsByKey.get(
                    new MessageHistoryRepository.ConversationSeqKey(convId, mapping.getSeq()));
            if (persistedSlot != null && !MessageSendFingerprint.matchesPersistedPayload(msg, persistedSlot)) {
                earliestConflict = earlierFailure(
                        earliestConflict,
                        new DeterministicFailure(
                                entry.firstOriginalIndex(),
                                "Conflicting ingress payload against persisted message identity: conversationId="
                                        + convId + ", serverMsgId=" + mapping.getServerMsgId()));
                continue;
            }
            if (mapping.getServerMsgId() != null && !mapping.getServerMsgId().isBlank()) {
                msg.setServerMsgId(mapping.getServerMsgId());
            }
            if (mapping.getSendTime() != null && mapping.getSendTime() > 0L) {
                msg.setSendTime(mapping.getSendTime());
                msg.setCreateTime(mapping.getSendTime());
            }
            validRecovered.put(entry.inboxKey(), mapping);
        }
        return new PersistedIdentityOutcome(validRecovered, earliestConflict);
    }

    private static <K, V> Map<K, V> safeMap(Map<K, V> map) {
        return map == null ? Map.of() : map;
    }

    private String canonicalConversationId(Message msg, MessageRouteDecision decision) {
        return decision.notification()
                ? ConversationIdUtil.buildNotificationConversationId(msg)
                : ConversationIdUtil.buildConversationId(msg);
    }

    private MessageHistoryRepository.ClientMessageIdentity tryBuildClientIdentity(Message message) {
        if (message == null
                || message.getSenderId() == null || message.getSenderId().isBlank()
                || message.getClientMsgId() == null || message.getClientMsgId().isBlank()
                || message.getChatType() == null) {
            return null;
        }
        if (message.getChatType() == ChatType.GROUP
                && (message.getGroupId() == null || message.getGroupId().isBlank())) {
            return null;
        }
        if (message.getChatType() == ChatType.PRIVATE
                && (message.getReceiverId() == null || message.getReceiverId().isBlank())) {
            return null;
        }
        if (message.getChatType() == ChatType.NOTIFICATION
                && (message.getReceiverId() == null || message.getReceiverId().isBlank())) {
            return null;
        }
        MessageRouteDecision decision = messagePolicyEngine.decide(message);
        String convId = canonicalConversationId(message, decision);
        if (convId == null || convId.isBlank()) {
            return null;
        }
        return new MessageHistoryRepository.ClientMessageIdentity(
                convId, message.getSenderId(), message.getClientMsgId());
    }

    /**
     * 当配置显式开启跳过窗口（{@code > 0}）时，仅对超出窗口或无 {@code sendTime} 的消息回查持久映射；
     * 默认 {@code 0} 始终批查持久映射，彻底消除 Redis 过期/切主后带新鲜 {@code sendTime} 重放引发的双重定序。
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
            if (message.getServerMsgId() == null || message.getServerMsgId().isBlank()) {
                earliestFailure = new DeterministicFailure(origIdx, "Ingress message requires serverMsgId");
                break;
            }
            if (message.getChatType() == ChatType.GROUP
                    && (message.getGroupId() == null || message.getGroupId().isBlank()
                    || message.getSenderId() == null || message.getSenderId().isBlank())) {
                earliestFailure = new DeterministicFailure(origIdx, "Group ingress requires groupId and senderId");
                break;
            }
            String key = inboxKey(message);
            String fingerprint = IngressMessageFingerprint.payload(message);
            MessageHistoryRepository.ClientMessageIdentity clientIdentity = tryBuildClientIdentity(message);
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
            UniqueIngressEntry created = new UniqueIngressEntry(key, fingerprint, message, origIdx);
            uniqueByKey.put(key, created);
            if (clientIdentity != null) {
                uniqueByClientId.put(clientIdentity, created);
            }
        }
        return new PreparedBatch(new ArrayList<>(uniqueByKey.values()), earliestFailure);
    }

    private GroupPermissionOutcome validateGroupSendPermissions(List<ClaimedIngressEntry> entries) {
        Map<String, Map<String, Integer>> senderFirstIndexByGroup = new LinkedHashMap<>();
        DeterministicFailure earliestDenied = null;
        for (ClaimedIngressEntry entry : entries) {
            Message message = entry.message();
            if (message.getChatType() != ChatType.GROUP) {
                continue;
            }
            senderFirstIndexByGroup
                    .computeIfAbsent(message.getGroupId(), ignored -> new LinkedHashMap<>())
                    .putIfAbsent(message.getSenderId(), entry.firstOriginalIndex());
        }
        Map<String, GroupMessageSendPermissionResult> results = new LinkedHashMap<>();
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Map<String, Integer>> groupEntry : senderFirstIndexByGroup.entrySet()) {
            String groupId = groupEntry.getKey();
            Map<String, Integer> senderIndices = groupEntry.getValue();
            int groupMinOrigIdx = senderIndices.values().iterator().next();
            if (earliestDenied != null && groupMinOrigIdx >= earliestDenied.originalIndex()) {
                continue;
            }
            List<String> uniqueSenderIds = new ArrayList<>(senderIndices.keySet());
            Map<String, GroupMessageSendPermissionDecision> resolvedDecisions = new LinkedHashMap<>(uniqueSenderIds.size());
            List<String> missedSenders = new ArrayList<>();
            GroupTypeEnum cachedGroupType = null;
            long cachedMembershipVersion = 0L;
            for (String senderId : uniqueSenderIds) {
                CachedGroupSenderPermission cached = groupPermissionCache.getIfPresent(
                        groupPermissionCacheKey(groupId, senderId), now);
                if (cached != null) {
                    resolvedDecisions.put(senderId, cached.decision());
                    cachedGroupType = cached.groupType();
                    cachedMembershipVersion = Math.max(cachedMembershipVersion, cached.membershipVersion());
                } else {
                    missedSenders.add(senderId);
                }
            }
            GroupMessageSendPermissionResult result;
            if (missedSenders.isEmpty() && cachedGroupType != null) {
                result = new GroupMessageSendPermissionResult();
                result.setGroupId(groupId);
                result.setGroupType(cachedGroupType);
                result.setMembershipVersion(cachedMembershipVersion);
                result.setDecisions(new ArrayList<>(resolvedDecisions.values()));
            } else {
                List<String> querySenders = missedSenders.isEmpty() ? uniqueSenderIds : missedSenders;
                GroupMessageSendPermissionResult fresh =
                        groupMembershipFacade.checkSendPermissions(groupId, querySenders);
                if (fresh == null || fresh.getGroupType() == null) {
                    throw new IllegalStateException("Group send permission provider returned incomplete result");
                }
                for (String senderId : querySenders) {
                    GroupMessageSendPermissionDecision decision = fresh.decisionFor(senderId);
                    String cacheKey = groupPermissionCacheKey(groupId, senderId);
                    if (decision != null && decision.isAllowed()) {
                        groupPermissionCache.put(
                                cacheKey,
                                new CachedGroupSenderPermission(
                                        fresh.getGroupType(), fresh.getMembershipVersion(), decision),
                                GROUP_PERMISSION_CACHE_TTL_MS,
                                now);
                    } else {
                        groupPermissionCache.invalidate(cacheKey);
                    }
                    if (decision != null) {
                        resolvedDecisions.put(senderId, decision);
                    }
                }
                result = new GroupMessageSendPermissionResult();
                result.setGroupId(groupId);
                result.setGroupType(fresh.getGroupType());
                result.setMembershipVersion(Math.max(cachedMembershipVersion, fresh.getMembershipVersion()));
                result.setDecisions(new ArrayList<>(resolvedDecisions.values()));
            }
            for (String senderId : uniqueSenderIds) {
                GroupMessageSendPermissionDecision decision = result.decisionFor(senderId);
                if (decision == null || !decision.isAllowed()) {
                    int failedIndex = senderIndices.get(senderId);
                    earliestDenied = earlierFailure(
                            earliestDenied,
                            new DeterministicFailure(
                                    failedIndex,
                                    "Group ingress sender is not allowed: groupId="
                                            + groupId + ", senderId=" + senderId + ", permission="
                                            + (decision == null ? "MISSING" : decision.permission().name())));
                }
            }
            results.put(groupId, result);
        }
        return new GroupPermissionOutcome(results, earliestDenied);
    }

    private static String groupPermissionCacheKey(String groupId, String senderId) {
        return groupId + '\0' + senderId;
    }

    private record CachedGroupSenderPermission(
            GroupTypeEnum groupType,
            long membershipVersion,
            GroupMessageSendPermissionDecision decision) {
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
                                    entry.message(),
                                    entry.firstOriginalIndex(),
                                    claim.assignedSeq()));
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
            if (!keysToReleaseOnError.isEmpty()) {
                // claimBatch 可能部分取得租约后才失败；release 仅作用于当前 owner。
                try {
                    ingressMessageInboxStore.releaseBatch(keysToReleaseOnError, ownerToken);
                } catch (RuntimeException releaseFailure) {
                    if (releaseFailure != exception) {
                        exception.addSuppressed(releaseFailure);
                    }
                }
            }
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
                IngressMessageFingerprint.serverMessageId(message.getServerMsgId()));
    }

    private void registerPendingHistoryCommitments(Map<String, List<Long>> seqsByConv) {
        if (conversationStateStore == null || seqsByConv == null || seqsByConv.isEmpty()) {
            return;
        }
        try {
            conversationStateStore.registerPendingHistorySeqsBatch(seqsByConv);
        } catch (RuntimeException exception) {
            // 仅作读路径安全前沿辅助；Redis 抖动不阻断水位推进，迟到落盘另有控制事件补齐兜底。
            log.warn("登记在途待落盘历史 seq 集合失败，conversations={}", seqsByConv.size(), exception);
        }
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

    private String groupFanoutJobId(String groupId, List<Message> messages) {
        try {
            StringBuilder identity = new StringBuilder()
                    .append(groupId.length()).append(':').append(groupId);
            for (Message message : messages) {
                String serverMsgId = message == null ? "" : Objects.toString(message.getServerMsgId(), "");
                identity.append('|').append(serverMsgId.length()).append(':').append(serverMsgId);
            }
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(identity.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private record IndexedMessage(int originalIndex, Message message) {
    }

    private record UniqueIngressEntry(
            String inboxKey,
            String payloadFingerprint,
            Message message,
            int firstOriginalIndex) {
    }

    private record ClaimedIngressEntry(
            String inboxKey,
            Message message,
            int firstOriginalIndex,
            long assignedSeq) {
    }

    private record DeterministicFailure(int originalIndex, String reason) {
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
            DeterministicFailure earliestFailure) {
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

    private record PersistedIdentityOutcome(
            Map<String, MessageIdMapping> recoveredMappingsByInboxKey,
            DeterministicFailure earliestFailure) {
    }

    private record SeqAssignmentResult(
            long beginSeq,
            long endSeq,
            long lastMaxSeq) {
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
