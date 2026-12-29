package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.GroupSendPermissionCode;
import com.cheeseocean.im.common.api.event.GroupFanoutEvent;
import com.cheeseocean.im.common.api.group.GroupMemberPage;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionDecision;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionResult;
import com.cheeseocean.im.common.core.cache.BoundedLocalCache;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import com.cheeseocean.im.common.core.queue.BatchMessageProcessingException;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.annotation.QueueListener;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.store.fanout.GroupFanoutJobStore;
import com.cheeseocean.im.postmaster.sender.MessageProducer;
import com.cheeseocean.im.postmaster.service.GroupFanoutPlanner;
import com.cheeseocean.im.postmaster.service.GroupMembershipFacade;
import com.cheeseocean.im.postmaster.service.UserMaxSeqPersistenceWriter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 普通群写扩散 worker，隔离成员枚举与 O(成员数) 投递对 ingress consumer 的阻塞。
 *
 * @author xxxcrel
 */
@Component
public class GroupFanoutEventListener {

    private static final long MEMBER_PAGE_CACHE_TTL_MS = 30_000L;
    private static final int MEMBER_PAGE_CACHE_MAX_ENTRIES = 10_000;

    private final ObjectMapper objectMapper;
    private final GroupMembershipFacade groupMembershipFacade;
    private final GroupFanoutPlanner planner;
    private final MessageProducer messageProducer;
    private final ConversationStateStore conversationStateStore;
    private final ConversationViewReadyCoordinator viewReadyCoordinator;
    private final UserMaxSeqPersistenceWriter persistenceWriter;
    private final GroupFanoutJobStore fanoutJobStore;
    private final int memberPageSize;
    private final long jobLeaseMillis;
    // (groupId, membershipVersion, cursor, pageSize) 对应不可变成员快照，进程内短 TTL 缓存无脏读风险。
    private final BoundedLocalCache<String, GroupMemberPage> memberPageCache =
            new BoundedLocalCache<>(MEMBER_PAGE_CACHE_MAX_ENTRIES);

    @DubboReference(check = false, retries = 0)
    private ConversationService conversationService;

    /**
     * Spring 主注入构造器。
     */
    @Autowired
    public GroupFanoutEventListener(
            ObjectMapper objectMapper,
            GroupMembershipFacade groupMembershipFacade,
            GroupFanoutPlanner planner,
            MessageProducer messageProducer,
            ConversationStateStore conversationStateStore,
            ConversationViewReadyCoordinator viewReadyCoordinator,
            UserMaxSeqPersistenceWriter persistenceWriter,
            GroupFanoutJobStore fanoutJobStore,
            @Value("${cheeseim.delivery.group-fanout.member-page-size:500}")
            int memberPageSize,
            @Value("${cheeseim.delivery.group-fanout.job-lease-seconds:60}")
            long jobLeaseSeconds) {
        this.objectMapper = objectMapper;
        this.groupMembershipFacade = groupMembershipFacade;
        this.planner = planner;
        this.messageProducer = messageProducer;
        this.conversationStateStore = conversationStateStore;
        this.viewReadyCoordinator = viewReadyCoordinator;
        this.persistenceWriter = persistenceWriter;
        this.fanoutJobStore = fanoutJobStore;
        this.memberPageSize = Math.min(2_000, Math.max(planner.batchSize(), memberPageSize));
        this.jobLeaseMillis = Math.min(60L, Math.max(10L, jobLeaseSeconds)) * 1_000L;
    }

    /**
     * 兼容未显式装配 {@link ConversationViewReadyCoordinator} 的测试构造器。
     */
    public GroupFanoutEventListener(
            ObjectMapper objectMapper,
            GroupMembershipFacade groupMembershipFacade,
            GroupFanoutPlanner planner,
            MessageProducer messageProducer,
            ConversationStateStore conversationStateStore,
            UserMaxSeqPersistenceWriter persistenceWriter,
            GroupFanoutJobStore fanoutJobStore,
            int memberPageSize,
            long jobLeaseSeconds) {
        this(
                objectMapper,
                groupMembershipFacade,
                planner,
                messageProducer,
                conversationStateStore,
                new ConversationViewReadyCoordinator(conversationStateStore),
                persistenceWriter,
                fanoutJobStore,
                memberPageSize,
                jobLeaseSeconds);
    }

    @QueueListener(
            topic = TopicNames.GROUP_FANOUT,
            group = "postmaster-group-fanout",
            batch = true,
            batchSize = 32,
            batchIntervalMs = 5,
            groupByKey = false)
    public void onBatch(List<byte[]> payloads) {
        if (payloads == null || payloads.isEmpty()) {
            return;
        }
        for (int i = 0; i < payloads.size(); i++) {
            try {
                onMessage(payloads.get(i));
            } catch (BatchMessageProcessingException exception) {
                throw exception;
            } catch (RuntimeException exception) {
                throw new BatchMessageProcessingException(i, SafeLogSanitizer.exceptionSummary(exception), exception);
            }
        }
    }

    public void onMessage(byte[] payload) {
        long startedAt = ImMetrics.startTimer();
        try {
            handle(objectMapper.readValue(payload, GroupFanoutEvent.class));
            ImMetrics.messageStageLatency(OpsConstants.STAGE_GROUP_FANOUT, System.nanoTime() - startedAt);
        } catch (RuntimeException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new IllegalArgumentException("Malformed group fanout event", exception);
        }
    }

    void handle(GroupFanoutEvent event) {
        List<Message> messages = event == null ? List.of() : event.getMessages();
        if (event == null || event.getJobId() == null || event.getJobId().isBlank()
                || event.getGroupId() == null || event.getGroupId().isBlank() || messages.isEmpty()) {
            throw new IllegalArgumentException("Group fanout identity and messages are required");
        }
        long minSeq = messages.stream().mapToLong(Message::getSeq).min().orElseThrow();
        long maxSeq = messages.stream().mapToLong(Message::getSeq).max().orElseThrow();
        if (event.getMembershipVersion() <= 0L) {
            throw new IllegalStateException(
                    "Group membership version is required: jobId=" + event.getJobId());
        }
        String targetViewReadyValue = ConversationStateStore.groupViewReadyValue(event.getMembershipVersion());
        ConversationViewReadyCoordinator.ProbeClaimResult expectedViewReadyClaim = event.isCreateConversation()
                ? viewReadyCoordinator.resolveGroupExpectedReadyToken(event.getConversationId())
                : null;
        GroupMemberPage firstPage = loadMemberPageCached(
                event.getGroupId(),
                event.getMembershipVersion(),
                Long.MIN_VALUE,
                "",
                "",
                memberPageSize);
        if (firstPage == null || !firstPage.isHasMore()) {
            PageOutcome outcome = processPage(event, messages, minSeq, maxSeq, firstPage);
            if (event.isCreateConversation() && outcome.allMembersReadyForEventVersion()) {
                viewReadyCoordinator.markGroupViewReadySafely(
                        event.getConversationId(), expectedViewReadyClaim, targetViewReadyValue);
            }
            return;
        }
        processMultiPageJob(event, messages, minSeq, maxSeq, firstPage, expectedViewReadyClaim);
    }

    /**
     * 多页普通群写扩散持久化作业循环：租约认领 → 游标分页推进与检查点 → 全部完成后标记就绪；
     * 异常退出时仅释放当前 owner 持有且代次匹配的租约。
     */
    private void processMultiPageJob(
            GroupFanoutEvent event,
            List<Message> messages,
            long minSeq,
            long maxSeq,
            GroupMemberPage firstPage,
            ConversationViewReadyCoordinator.ProbeClaimResult expectedViewReadyClaim) {
        String ownerToken = UUID.randomUUID().toString();
        GroupFanoutJobStore.Claim claim =
                claimWithWait(event.getJobId(), event.getMembershipVersion(), ownerToken);
        if (claim.status() == GroupFanoutJobStore.ClaimStatus.COMPLETED) {
            return;
        }
        if (claim.status() != GroupFanoutJobStore.ClaimStatus.ACQUIRED) {
            throw new IllegalStateException("Group fanout job lease is busy: " + event.getJobId());
        }
        if (claim.membershipVersion() <= 0L) {
            throw new IllegalStateException(
                    "Group fanout job has no persisted membership version: " + event.getJobId());
        }
        String claimReadyValue = ConversationStateStore.groupViewReadyValue(claim.membershipVersion());
        try {
            long afterJoinedVersion = claim.joinedVersion();
            String afterUserId = claim.userId();
            String afterEpochId = claim.epochId();
            GroupMemberPage prefetchedPage =
                    claim.membershipVersion() == event.getMembershipVersion()
                            && afterJoinedVersion == Long.MIN_VALUE
                            && nullSafe(afterUserId).isEmpty()
                            && nullSafe(afterEpochId).isEmpty()
                            ? firstPage
                            : null;
            boolean startedFromBeginning = prefetchedPage != null;
            boolean allPagesReady = true;
            while (true) {
                GroupMemberPage page = prefetchedPage;
                prefetchedPage = null;
                if (page == null) {
                    page = loadMemberPageCached(
                            event.getGroupId(),
                            claim.membershipVersion(),
                            afterJoinedVersion,
                            afterUserId,
                            afterEpochId,
                            memberPageSize);
                }
                List<String> members = page == null ? List.of() : page.getUserIds();
                if (members.isEmpty()) {
                    if (page != null && page.isHasMore()) {
                        throw new IllegalStateException("Group member page cannot be empty when hasMore=true");
                    }
                    requireCompleted(event.getJobId(), ownerToken, claim.generation());
                    if (event.isCreateConversation() && startedFromBeginning && allPagesReady) {
                        viewReadyCoordinator.markGroupViewReadySafely(
                                event.getConversationId(), expectedViewReadyClaim, claimReadyValue);
                    }
                    return;
                }
                allPagesReady &= processPage(event, messages, minSeq, maxSeq, page)
                        .allMembersReadyForEventVersion();
                if (!page.isHasMore()) {
                    requireCompleted(event.getJobId(), ownerToken, claim.generation());
                    if (event.isCreateConversation() && startedFromBeginning && allPagesReady) {
                        viewReadyCoordinator.markGroupViewReadySafely(
                                event.getConversationId(), expectedViewReadyClaim, claimReadyValue);
                    }
                    return;
                }
                if (!cursorAdvanced(
                        afterJoinedVersion,
                        afterUserId,
                        afterEpochId,
                        page.getNextJoinedVersion(),
                        page.getNextUserId(),
                        page.getNextEpochId())) {
                    throw new IllegalStateException("Group member cursor did not advance");
                }
                boolean checkpointed = fanoutJobStore.checkpoint(
                        event.getJobId(),
                        ownerToken,
                        claim.generation(),
                        page.getNextJoinedVersion(),
                        page.getNextUserId(),
                        page.getNextEpochId(),
                        System.currentTimeMillis() + jobLeaseMillis);
                if (!checkpointed) {
                    throw new IllegalStateException(
                            "Group fanout job lost lease before checkpoint: " + event.getJobId());
                }
                afterJoinedVersion = page.getNextJoinedVersion();
                afterUserId = page.getNextUserId();
                afterEpochId = page.getNextEpochId();
            }
        } catch (RuntimeException exception) {
            fanoutJobStore.release(event.getJobId(), ownerToken, claim.generation());
            throw exception;
        }
    }

    private PageOutcome processPage(
            GroupFanoutEvent event,
            List<Message> messages,
            long minSeq,
            long maxSeq,
            GroupMemberPage page) {
        List<String> members = page == null ? List.of() : page.getUserIds();
        if (members.isEmpty()) {
            if (page != null && page.isHasMore()) {
                throw new IllegalStateException("Group member page cannot be empty when hasMore=true");
            }
            return new PageOutcome(false);
        }
        // 取消息原成员版本页与当前群成员授权的交集：剔除已退群/解散成员，严禁扩大到后续新入群成员。
        GroupMessageSendPermissionResult permissionResult =
                groupMembershipFacade.checkFanoutReceivePermissions(
                        event.getGroupId(), event.getMembershipVersion(), members);
        if (permissionResult == null || permissionResult.getDecisions() == null) {
            throw new IllegalStateException(
                    "Group authorization provider returned incomplete result: groupId=" + event.getGroupId());
        }
        List<String> authorizedMembers = new ArrayList<>(members.size());
        for (String memberId : members) {
            if (memberId == null || memberId.isBlank()) {
                continue;
            }
            GroupMessageSendPermissionDecision decision = permissionResult.decisionFor(memberId);
            if (decision != null && isAuthorizedToReceive(decision.permission())) {
                authorizedMembers.add(memberId);
            }
        }
        if (authorizedMembers.isEmpty()) {
            return new PageOutcome(false);
        }
        boolean pageReady = true;
        if (event.isCreateConversation()) {
            if (conversationService == null) {
                throw new IllegalStateException("ConversationService is unavailable for group conversation creation");
            }
            pageReady = conversationService.ensureGroupChatConversations(
                    event.getGroupId(), event.getConversationId(), authorizedMembers, maxSeq);
        }
        for (List<String> batch : planner.partition(authorizedMembers)) {
            fanoutBatch(event, messages, minSeq, maxSeq, batch);
        }
        boolean sameMembershipVersion = permissionResult.getMembershipVersion() <= 0L
                || permissionResult.getMembershipVersion() == event.getMembershipVersion();
        return new PageOutcome(pageReady && sameMembershipVersion && authorizedMembers.size() == members.size());
    }

    private static boolean isAuthorizedToReceive(GroupSendPermissionCode code) {
        return code == GroupSendPermissionCode.ALLOWED || code == GroupSendPermissionCode.MEMBER_MUTED;
    }

    private record PageOutcome(boolean allMembersReadyForEventVersion) {
    }

    private GroupFanoutJobStore.Claim claimWithWait(
            String jobId,
            long membershipVersion,
            String ownerToken) {
        // 单次消费线程内等待租约上限收敛至 3s，避免批量内多条 BUSY 任务串联阻塞超过 max.poll.interval.ms。
        long waitDeadline = System.currentTimeMillis() + Math.min(jobLeaseMillis, 3_000L);
        while (true) {
            long now = System.currentTimeMillis();
            GroupFanoutJobStore.Claim claim =
                    fanoutJobStore.claim(
                            jobId, membershipVersion, ownerToken, now, jobLeaseMillis);
            if (claim.status() != GroupFanoutJobStore.ClaimStatus.BUSY) {
                return claim;
            }
            long remaining = Math.min(waitDeadline, claim.leaseUntil()) - now;
            if (remaining <= 0L) {
                return claim;
            }
            try {
                Thread.sleep(Math.min(500L, remaining));
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for fanout job lease", exception);
            }
        }
    }

    private void requireCompleted(String jobId, String ownerToken, long generation) {
        if (!fanoutJobStore.complete(jobId, ownerToken, generation, System.currentTimeMillis())) {
            throw new IllegalStateException("Group fanout job lost lease before completion: " + jobId);
        }
    }

    private void fanoutBatch(
            GroupFanoutEvent event,
            List<Message> messages,
            long minSeq,
            long maxSeq,
            List<String> batch) {
        List<KeyedMessage<String>> targets = new ArrayList<>(batch.size());
        List<ConversationStateStore.UserMaxSeqAdvance> advances = new ArrayList<>(batch.size());
        for (String memberId : batch) {
            targets.add(new KeyedMessage<>(planner.deliveryKey(event.getGroupId(), memberId), memberId));
            List<Long> unreadSeqs = messages.stream()
                    .filter(message -> message != null
                            && !memberId.equals(message.getSenderId())
                            && (message.getOptions() == null
                            || !Boolean.FALSE.equals(message.getOptions().getNeedUnreadCount())))
                    .map(Message::getSeq)
                    .sorted()
                    .toList();
            advances.add(new ConversationStateStore.UserMaxSeqAdvance(
                    memberId, event.getConversationId(), maxSeq, minSeq, unreadSeqs));
        }
        // 先整批推进成员热 maxSeq 与未读增量，再发布 DELIVERY，避免极快投递下客户端回执跑赢 uc:max 更新。
        conversationStateStore.advanceUserMaxSeqBatch(advances);
        messageProducer.publishForTargets(messages, targets);
        for (String memberId : batch) {
            persistenceWriter.enqueue(memberId, event.getConversationId(), maxSeq);
        }
    }

    private boolean cursorAdvanced(
            long previousVersion,
            String previousUserId,
            String previousEpochId,
            long nextVersion,
            String nextUserId,
            String nextEpochId) {
        if (nextVersion != previousVersion) {
            return nextVersion > previousVersion;
        }
        int userComparison = nullSafe(nextUserId).compareTo(nullSafe(previousUserId));
        if (userComparison != 0) {
            return userComparison > 0;
        }
        return nullSafe(nextEpochId).compareTo(nullSafe(previousEpochId)) > 0;
    }

    private GroupMemberPage loadMemberPageCached(
            String groupId,
            long membershipVersion,
            long afterJoinedVersion,
            String afterUserId,
            String afterEpochId,
            int pageSize) {
        String key = groupId + "|" + membershipVersion + "|" + afterJoinedVersion + "|"
                + nullSafe(afterUserId) + "|" + nullSafe(afterEpochId) + "|" + pageSize;
        long now = System.currentTimeMillis();
        GroupMemberPage cached = memberPageCache.getIfPresent(key, now);
        if (cached != null) {
            return cached;
        }
        GroupMemberPage loaded = groupMembershipFacade.loadGroupMembersPage(
                groupId, membershipVersion, afterJoinedVersion, afterUserId, afterEpochId, pageSize);
        if (loaded != null) {
            memberPageCache.put(key, loaded, MEMBER_PAGE_CACHE_TTL_MS, now);
        }
        return loaded;
    }

    private String nullSafe(String value) {
        return value == null ? "" : value;
    }
}
