package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.event.GroupFanoutEvent;
import com.cheeseocean.im.common.api.group.GroupFanoutReceivePermissionResult;
import com.cheeseocean.im.common.api.group.GroupMemberPage;
import com.cheeseocean.im.common.core.cache.BoundedLocalCache;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import com.cheeseocean.im.common.core.queue.BatchMessageProcessingException;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.annotation.QueueListener;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.postmaster.sender.MessageProducer;
import com.cheeseocean.im.postmaster.service.GroupFanoutPlanner;
import com.cheeseocean.im.postmaster.service.GroupMembershipFacade;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
    private final int memberPageSize;
    // (groupId, membershipVersion, cursor, pageSize) 对应不可变成员快照，进程内短 TTL 缓存无脏读风险。
    private final BoundedLocalCache<String, GroupMemberPage> memberPageCache =
            new BoundedLocalCache<>(MEMBER_PAGE_CACHE_MAX_ENTRIES);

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
            @Value("${cheeseim.delivery.group-fanout.member-page-size:500}")
            int memberPageSize) {
        this.objectMapper = objectMapper;
        this.groupMembershipFacade = groupMembershipFacade;
        this.planner = planner;
        this.messageProducer = messageProducer;
        this.conversationStateStore = conversationStateStore;
        this.memberPageSize = Math.min(2_000, Math.max(planner.batchSize(), memberPageSize));
    }

    @QueueListener(
            topic = TopicNames.GROUP_FANOUT,
            group = "postmaster-group-fanout",
            batch = true,
            batchSize = 32,
            batchIntervalMs = 15,
            groupByKey = false)
    public void onBatch(List<byte[]> payloads) {
        if (payloads == null || payloads.isEmpty()) {
            return;
        }
        Map<FanoutMergeKey, MergedGroupBatch> mergedByGroup = new LinkedHashMap<>();
        for (int i = 0; i < payloads.size(); i++) {
            GroupFanoutEvent event;
            try {
                event = objectMapper.readValue(payloads.get(i), GroupFanoutEvent.class);
                validateEvent(event);
            } catch (BatchMessageProcessingException exception) {
                throw exception;
            } catch (Exception exception) {
                throw new BatchMessageProcessingException(i, SafeLogSanitizer.exceptionSummary(exception), exception);
            }
            FanoutMergeKey key = new FanoutMergeKey(
                    event.getGroupId(), event.getConversationId(), event.getMembershipVersion());
            int index = i;
            MergedGroupBatch batch = mergedByGroup.computeIfAbsent(
                    key, ignored -> new MergedGroupBatch(index, event));
            batch.addMessages(event.getMessages());
        }
        for (MergedGroupBatch batch : mergedByGroup.values()) {
            long startedAt = ImMetrics.startTimer();
            try {
                handle(batch.toEvent());
                ImMetrics.messageStageLatency(OpsConstants.STAGE_GROUP_FANOUT, System.nanoTime() - startedAt);
            } catch (BatchMessageProcessingException exception) {
                throw exception;
            } catch (RuntimeException exception) {
                throw new BatchMessageProcessingException(
                        batch.firstIndex, SafeLogSanitizer.exceptionSummary(exception), exception);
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

    private void validateEvent(GroupFanoutEvent event) {
        List<Message> messages = event == null ? List.of() : event.getMessages();
        if (event == null || event.getJobId() == null || event.getJobId().isBlank()
                || event.getGroupId() == null || event.getGroupId().isBlank() || messages.isEmpty()) {
            throw new IllegalArgumentException("Group fanout identity and messages are required");
        }
        if (event.getMembershipVersion() <= 0L) {
            throw new IllegalStateException(
                    "Group membership version is required: jobId=" + event.getJobId());
        }
    }

    private record FanoutMergeKey(String groupId, String conversationId, long membershipVersion) {
    }

    private static final class MergedGroupBatch {
        private final int firstIndex;
        private final GroupFanoutEvent firstEvent;
        private final List<Message> messages = new ArrayList<>();
        private int eventCount;

        private MergedGroupBatch(int firstIndex, GroupFanoutEvent firstEvent) {
            this.firstIndex = firstIndex;
            this.firstEvent = firstEvent;
        }

        private void addMessages(List<Message> batchMessages) {
            this.messages.addAll(batchMessages);
            this.eventCount++;
        }

        private GroupFanoutEvent toEvent() {
            if (eventCount == 1) {
                return firstEvent;
            }
            GroupFanoutEvent merged = new GroupFanoutEvent();
            merged.setJobId(firstEvent.getJobId());
            merged.setGroupId(firstEvent.getGroupId());
            merged.setConversationId(firstEvent.getConversationId());
            merged.setMembershipVersion(firstEvent.getMembershipVersion());
            merged.setMessages(messages);
            return merged;
        }
    }

    void handle(GroupFanoutEvent event) {
        validateEvent(event);
        List<Message> messages = event.getMessages();
        long afterJoinedVersion = Long.MIN_VALUE;
        String afterUserId = "";
        String afterEpochId = "";
        // 普通群成员上限 500 人且默认 memberPageSize=500，单次消费内按内存游标顺序拉齐全部页；失败直接抛异常由 Kafka 容器重试。
        while (true) {
            GroupMemberPage page = loadMemberPageCached(
                    event.getGroupId(),
                    event.getMembershipVersion(),
                    afterJoinedVersion,
                    afterUserId,
                    afterEpochId,
                    memberPageSize);
            processPage(event, messages, event.getMembershipVersion(), page);
            if (page == null || !page.isHasMore()) {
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
            afterJoinedVersion = page.getNextJoinedVersion();
            afterUserId = page.getNextUserId();
            afterEpochId = page.getNextEpochId();
        }
    }

    private void processPage(
            GroupFanoutEvent event,
            List<Message> messages,
            long pageMembershipVersion,
            GroupMemberPage page) {
        List<String> members = page == null ? List.of() : page.getUserIds();
        if (members.isEmpty()) {
            if (page != null && page.isHasMore()) {
                throw new IllegalStateException("Group member page cannot be empty when hasMore=true");
            }
            return;
        }
        // 取消息原成员版本页与当前群成员授权的交集：剔除已退群/解散成员，严禁扩大到后续新入群成员。
        GroupFanoutReceivePermissionResult permissionResult =
                groupMembershipFacade.checkFanoutReceivePermissions(
                        event.getGroupId(), pageMembershipVersion, members);
        if (permissionResult == null || permissionResult.getAuthorizedMemberIds() == null) {
            throw new IllegalStateException(
                    "Group authorization provider returned incomplete result: groupId=" + event.getGroupId());
        }
        if (permissionResult.getCurrentMembershipVersion() <= 0L) {
            return;
        }
        Set<String> authorizedIds = new HashSet<>(permissionResult.getAuthorizedMemberIds());
        List<String> authorizedMembers = members.stream()
                .filter(memberId -> memberId != null && !memberId.isBlank())
                .filter(authorizedIds::contains)
                .toList();
        if (authorizedMembers.isEmpty()) {
            return;
        }
        for (List<String> batch : planner.partition(authorizedMembers)) {
            fanoutBatch(event, messages, batch);
        }
    }

    private void fanoutBatch(
            GroupFanoutEvent event,
            List<Message> messages,
            List<String> batch) {
        List<KeyedMessage<String>> targets = new ArrayList<>(batch.size());
        for (String memberId : batch) {
            targets.add(new KeyedMessage<>(planner.deliveryKey(event.getGroupId(), memberId), memberId));
        }
        messageProducer.publishForTargets(messages, targets);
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
