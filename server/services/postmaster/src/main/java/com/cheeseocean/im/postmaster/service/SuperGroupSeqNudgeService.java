package com.cheeseocean.im.postmaster.service;

import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchPayload;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.group.GroupMemberPage;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import com.cheeseocean.im.common.core.cache.BoundedLocalCache;
import com.cheeseocean.im.common.core.concurrent.DaemonThreadFactory;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import jakarta.annotation.PreDestroy;
import org.apache.dubbo.config.annotation.DubboReference;
import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 超级大群（{@code SUPER_GROUP}）读扩散轻量水位提示服务。
 *
 * <p>按群粒度合并待提示的最高序号与成员版本，按时间窗（默认 2000ms）与单轮页数上限（默认 20 页）
 * 受控续跑余页，确保超大群仅发送单条消息后静默也能逐步覆盖尾部在线成员；提示仅作在线加速，
 * 提示丢失或节点重启后，授权成员仍可通过会话水位查询与拉取发现完整消息。</p>
 */
@Component
public class SuperGroupSeqNudgeService {

    private static final Logger log = CommonLoggers.POSTMASTER;
    private static final int MAX_TRACKED_GROUPS = 50_000;
    private static final int MEMBER_PAGE_SIZE = 200;
    private static final long CURSOR_TTL_MILLIS = 300_000L;
    private static final long MEMBER_PAGE_CACHE_TTL_MS = 30_000L;
    private static final int MEMBER_PAGE_CACHE_MAX_ENTRIES = 10_000;

    private final GroupMembershipFacade groupMembershipFacade;
    private final boolean enabled;
    private final long nudgeIntervalMillis;
    private final int maxPagesPerNudge;
    private final BoundedLocalCache<String, Boolean> nudgeThrottleCache =
            new BoundedLocalCache<>(MAX_TRACKED_GROUPS);
    private final BoundedLocalCache<String, NudgeCursor> nudgeCursorCache =
            new BoundedLocalCache<>(MAX_TRACKED_GROUPS);
    // (groupId, membershipVersion, cursor, pageSize) 对应不可变成员快照，短 TTL 缓存避免高频 nudge 重复打穿 DB。
    private final BoundedLocalCache<String, GroupMemberPage> memberPageCache =
            new BoundedLocalCache<>(MEMBER_PAGE_CACHE_MAX_ENTRIES);
    /** 待提示的按群合并最新目标（高水位 + 成员版本），有界防止异常群数导致内存无界增长。 */
    private final ConcurrentHashMap<String, PendingNudge> pendingNudges = new ConcurrentHashMap<>();
    /** 已安排延迟续跑的群集合，保证同一群至多存在一个延迟续跑任务。 */
    private final Set<String> scheduledContinuations = ConcurrentHashMap.newKeySet();
    private final Executor executor;
    private final ExecutorService ownedExecutor;
    private final ScheduledExecutorService continuationScheduler;
    private final ScheduledExecutorService ownedScheduler;

    @DubboReference(check = false, retries = 0)
    private ControlNotificationDispatcher controlNotificationDispatcher;

    @Autowired
    public SuperGroupSeqNudgeService(
            GroupMembershipFacade groupMembershipFacade,
            @Value("${cheeseim.delivery.super-group.nudge-enabled:true}") boolean enabled,
            @Value("${cheeseim.delivery.super-group.nudge-interval-ms:2000}") long nudgeIntervalMillis,
            @Value("${cheeseim.delivery.super-group.nudge-max-pages:20}") int maxPagesPerNudge,
            @Value("${cheeseim.delivery.super-group.nudge-threads:16}") int threads,
            @Value("${cheeseim.delivery.super-group.nudge-queue-capacity:4096}") int queueCapacity) {
        this.groupMembershipFacade = groupMembershipFacade;
        this.enabled = enabled;
        this.nudgeIntervalMillis = Math.max(100L, nudgeIntervalMillis);
        this.maxPagesPerNudge = Math.max(1, maxPagesPerNudge);
        int poolSize = Math.max(1, threads);
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                poolSize,
                poolSize,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(Math.max(64, queueCapacity)),
                new DaemonThreadFactory("super-group-nudge-"),
                new ThreadPoolExecutor.DiscardOldestPolicy());
        this.executor = pool;
        this.ownedExecutor = pool;
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
                new DaemonThreadFactory("super-group-nudge-sched-"));
        this.continuationScheduler = scheduler;
        this.ownedScheduler = scheduler;
    }

    SuperGroupSeqNudgeService(
            GroupMembershipFacade groupMembershipFacade,
            ControlNotificationDispatcher controlNotificationDispatcher,
            boolean enabled,
            long nudgeIntervalMillis,
            int maxPagesPerNudge,
            Executor executor) {
        this(groupMembershipFacade, controlNotificationDispatcher, enabled,
                nudgeIntervalMillis, maxPagesPerNudge, executor, null);
    }

    SuperGroupSeqNudgeService(
            GroupMembershipFacade groupMembershipFacade,
            ControlNotificationDispatcher controlNotificationDispatcher,
            boolean enabled,
            long nudgeIntervalMillis,
            int maxPagesPerNudge,
            Executor executor,
            ScheduledExecutorService continuationScheduler) {
        this.groupMembershipFacade = groupMembershipFacade;
        this.controlNotificationDispatcher = controlNotificationDispatcher;
        this.enabled = enabled;
        this.nudgeIntervalMillis = Math.max(100L, nudgeIntervalMillis);
        this.maxPagesPerNudge = Math.max(1, maxPagesPerNudge);
        this.executor = executor;
        this.ownedExecutor = null;
        this.continuationScheduler = continuationScheduler;
        this.ownedScheduler = null;
    }

    /**
     * 按群合并最新待提示的最高序号与成员版本；超出节流窗口立即执行一轮有界页扫描，
     * 节流窗口内则记录待合并目标并在窗口到期后由受控续跑器补发，避免单条消息或突发末尾水位丢失。
     */
    public void nudgeIfDue(String groupId, String conversationId, long maxSeq, long membershipVersion) {
        if (!enabled || groupId == null || groupId.isBlank()
                || conversationId == null || conversationId.isBlank()
                || maxSeq <= 0L || membershipVersion <= 0L
                || controlNotificationDispatcher == null) {
            return;
        }
        if (pendingNudges.size() >= MAX_TRACKED_GROUPS && !pendingNudges.containsKey(groupId)) {
            ImMetrics.superGroupNudge("capacity_dropped");
            return;
        }
        pendingNudges.compute(groupId, (ignored, existing) -> mergePending(existing, conversationId, maxSeq, membershipVersion));

        long now = System.currentTimeMillis();
        if (Boolean.TRUE.equals(nudgeThrottleCache.getIfPresent(groupId, now))) {
            scheduleContinuationIfAvailable(groupId);
            return;
        }
        nudgeThrottleCache.put(groupId, Boolean.TRUE, nudgeIntervalMillis, now);
        submitNudgeSlice(groupId);
    }

    private static PendingNudge mergePending(
            PendingNudge existing,
            String conversationId,
            long maxSeq,
            long membershipVersion) {
        if (existing == null) {
            return new PendingNudge(conversationId, maxSeq, membershipVersion);
        }
        long nextSeq = Math.max(existing.maxSeq(), maxSeq);
        long nextVersion = Math.max(existing.membershipVersion(), membershipVersion);
        return new PendingNudge(conversationId, nextSeq, nextVersion);
    }

    private void submitNudgeSlice(String groupId) {
        try {
            executor.execute(() -> dispatchNudgePages(groupId));
        } catch (RejectedExecutionException exception) {
            ImMetrics.superGroupNudge("rejected");
        }
    }

    private void scheduleContinuationIfAvailable(String groupId) {
        if (continuationScheduler == null || continuationScheduler.isShutdown()) {
            return;
        }
        if (!scheduledContinuations.add(groupId)) {
            return;
        }
        try {
            continuationScheduler.schedule(() -> {
                scheduledContinuations.remove(groupId);
                if (!pendingNudges.containsKey(groupId)) {
                    return;
                }
                nudgeThrottleCache.put(groupId, Boolean.TRUE, nudgeIntervalMillis, System.currentTimeMillis());
                submitNudgeSlice(groupId);
            }, nudgeIntervalMillis, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException exception) {
            scheduledContinuations.remove(groupId);
            ImMetrics.superGroupNudge("rejected");
        }
    }

    private void dispatchNudgePages(String groupId) {
        PendingNudge target = pendingNudges.get(groupId);
        if (target == null) {
            return;
        }
        String conversationId = target.conversationId();
        long maxSeq = target.maxSeq();
        long membershipVersion = target.membershipVersion();
        try {
            long now = System.currentTimeMillis();
            NudgeCursor saved = nudgeCursorCache.getIfPresent(groupId, now);
            long afterJoinedVersion = Long.MIN_VALUE;
            String afterUserId = "";
            String afterEpochId = "";
            // 超过单轮最大页数的超大群通过游标轮转向后推进，避免尾部成员永久收不到水位提示。
            if (saved != null && saved.membershipVersion() == membershipVersion) {
                afterJoinedVersion = saved.afterJoinedVersion();
                afterUserId = saved.afterUserId();
                afterEpochId = saved.afterEpochId();
            }
            String nudgeId = "nudge:" + conversationId + ":" + maxSeq;
            ServerEnvelope envelope = buildNudgeEnvelope(groupId, conversationId, maxSeq, nudgeId);
            boolean reachedEnd = false;
            for (int pageIndex = 0; pageIndex < maxPagesPerNudge; pageIndex++) {
                GroupMemberPage page = loadCachedMemberPage(
                        groupId, membershipVersion, afterJoinedVersion, afterUserId, afterEpochId);
                if (page == null || page.getUserIds() == null || page.getUserIds().isEmpty()) {
                    reachedEnd = true;
                    break;
                }
                List<ControlNotificationReq> batch = new ArrayList<>(page.getUserIds().size());
                for (String memberId : page.getUserIds()) {
                    if (memberId == null || memberId.isBlank()) {
                        continue;
                    }
                    ControlNotificationReq req = new ControlNotificationReq();
                    req.setUserId(memberId);
                    req.setDeliveryId(nudgeId + ":" + memberId);
                    req.setEnvelope(envelope);
                    batch.add(req);
                }
                if (!batch.isEmpty()) {
                    controlNotificationDispatcher.dispatchBatch(batch);
                    ImMetrics.superGroupNudge("dispatched");
                }
                if (!page.isHasMore()) {
                    reachedEnd = true;
                    break;
                }
                afterJoinedVersion = page.getNextJoinedVersion();
                afterUserId = page.getNextUserId() == null ? "" : page.getNextUserId();
                afterEpochId = page.getNextEpochId() == null ? "" : page.getNextEpochId();
            }
            if (reachedEnd) {
                nudgeCursorCache.invalidate(groupId);
                // 仅当处理期间未有更高水位或新版本到达时才清除待提示状态；否则续跑覆盖新水位。
                boolean cleared = pendingNudges.remove(groupId, target);
                if (!cleared && pendingNudges.containsKey(groupId)) {
                    scheduleContinuationIfAvailable(groupId);
                }
            } else {
                nudgeCursorCache.put(
                        groupId,
                        new NudgeCursor(membershipVersion, afterJoinedVersion, afterUserId, afterEpochId),
                        CURSOR_TTL_MILLIS,
                        System.currentTimeMillis());
                scheduleContinuationIfAvailable(groupId);
            }
        } catch (RuntimeException exception) {
            ImMetrics.superGroupNudge("error");
            log.warn("event=super_group_nudge_dispatch_failed groupId={} maxSeq={}",
                    groupId, maxSeq, SafeLogSanitizer.sanitizeThrowable(exception));
        }
    }

    private GroupMemberPage loadCachedMemberPage(
            String groupId,
            long membershipVersion,
            long afterJoinedVersion,
            String afterUserId,
            String afterEpochId) {
        String cacheKey = groupId + "|" + membershipVersion + "|" + afterJoinedVersion
                + "|" + afterUserId + "|" + afterEpochId + "|" + MEMBER_PAGE_SIZE;
        long now = System.currentTimeMillis();
        GroupMemberPage cached = memberPageCache.getIfPresent(cacheKey, now);
        if (cached != null) {
            return cached;
        }
        GroupMemberPage loaded = groupMembershipFacade.loadGroupMembersPage(
                groupId, membershipVersion, afterJoinedVersion, afterUserId, afterEpochId, MEMBER_PAGE_SIZE);
        if (loaded != null) {
            memberPageCache.put(cacheKey, loaded, MEMBER_PAGE_CACHE_TTL_MS, now);
        }
        return loaded;
    }

    private record PendingNudge(
            String conversationId,
            long maxSeq,
            long membershipVersion) {
    }

    private record NudgeCursor(
            long membershipVersion,
            long afterJoinedVersion,
            String afterUserId,
            String afterEpochId) {
    }

    static ServerEnvelope buildNudgeEnvelope(String groupId, String conversationId, long maxSeq, String nudgeId) {
        Message nudgeMsg = new Message();
        nudgeMsg.setServerMsgId(nudgeId);
        nudgeMsg.setClientMsgId(nudgeId);
        nudgeMsg.setChatType(ChatType.GROUP);
        nudgeMsg.setGroupId(groupId);
        nudgeMsg.setSeq(maxSeq);
        nudgeMsg.setContentType(ContentType.SEQ_NUDGE);
        String json = "{\"conversationId\":\"" + conversationId + "\",\"maxSeq\":" + maxSeq + "}";
        nudgeMsg.setContent(json.getBytes(StandardCharsets.UTF_8));
        long now = System.currentTimeMillis();
        nudgeMsg.setSendTime(now);
        nudgeMsg.setCreateTime(now);
        MessageOptions options = new MessageOptions();
        options.setNeedHistory(false);
        options.setNeedUnreadCount(false);
        options.setNeedOfflinePush(false);
        options.setNotification(true);
        nudgeMsg.setOptions(options);

        DispatchPayload payload = new DispatchPayload();
        payload.setMsg(nudgeMsg);
        payload.setDeliveryId(nudgeId);
        return ServerEnvelope.of(CommandType.CHAT_RECV, nudgeId, payload);
    }

    @PreDestroy
    public void shutdown() {
        if (ownedScheduler != null) {
            ownedScheduler.shutdownNow();
        }
        if (ownedExecutor != null) {
            ownedExecutor.shutdown();
        }
    }
}
