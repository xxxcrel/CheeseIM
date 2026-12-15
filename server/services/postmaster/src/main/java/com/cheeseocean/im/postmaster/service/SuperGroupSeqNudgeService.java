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
import com.cheeseocean.im.common.api.rpc.ControlNotificationDispatcher;
import com.cheeseocean.im.common.core.cache.BoundedLocalCache;
import com.cheeseocean.im.common.core.concurrent.DaemonThreadFactory;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import jakarta.annotation.PreDestroy;
import org.apache.dubbo.config.annotation.DubboReference;
import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 超级大群（{@code SUPER_GROUP}）读扩散轻量水位提示服务。
 *
 * <p>按群粒度时间窗节流（默认 2000ms）并限制单次最多扫描页数，构造标准 {@link DispatchPayload} 封装的
 * {@link ContentType#SEQ_NUDGE} 消息经 {@link ControlNotificationDispatcher#dispatchBatch} 仅向在线成员推送，
 * 不写历史、不写成员未读、不进入 {@code DELIVERY} 队列且不触发离线推送。</p>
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
    private final Executor executor;
    private final ExecutorService ownedExecutor;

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
    }

    SuperGroupSeqNudgeService(
            GroupMembershipFacade groupMembershipFacade,
            ControlNotificationDispatcher controlNotificationDispatcher,
            boolean enabled,
            long nudgeIntervalMillis,
            int maxPagesPerNudge,
            Executor executor) {
        this.groupMembershipFacade = groupMembershipFacade;
        this.controlNotificationDispatcher = controlNotificationDispatcher;
        this.enabled = enabled;
        this.nudgeIntervalMillis = Math.max(100L, nudgeIntervalMillis);
        this.maxPagesPerNudge = Math.max(1, maxPagesPerNudge);
        this.executor = executor;
        this.ownedExecutor = null;
    }

    /**
     * 若当前超级大群超过节流窗口，则异步向在线成员发送一次轻量 {@code SEQ_NUDGE} 水位提示。
     */
    public void nudgeIfDue(String groupId, String conversationId, long maxSeq, long membershipVersion) {
        if (!enabled || groupId == null || groupId.isBlank()
                || conversationId == null || conversationId.isBlank()
                || maxSeq <= 0L || membershipVersion <= 0L
                || controlNotificationDispatcher == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (Boolean.TRUE.equals(nudgeThrottleCache.getIfPresent(groupId, now))) {
            return;
        }
        nudgeThrottleCache.put(groupId, Boolean.TRUE, nudgeIntervalMillis, now);
        executor.execute(() -> dispatchNudgePages(groupId, conversationId, maxSeq, membershipVersion));
    }

    private void dispatchNudgePages(String groupId, String conversationId, long maxSeq, long membershipVersion) {
        try {
            long now = System.currentTimeMillis();
            NudgeCursor saved = nudgeCursorCache.getIfPresent(groupId, now);
            long afterJoinedVersion = Long.MIN_VALUE;
            String afterUserId = "";
            String afterEpochId = "";
            // 超过单轮最大页数的超大群通过游标轮转向后推进，避免第 2001+ 成员永久收不到水位提示。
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
            } else {
                nudgeCursorCache.put(
                        groupId,
                        new NudgeCursor(membershipVersion, afterJoinedVersion, afterUserId, afterEpochId),
                        CURSOR_TTL_MILLIS,
                        System.currentTimeMillis());
            }
        } catch (RuntimeException exception) {
            ImMetrics.superGroupNudge("error");
            log.warn("超级大群轻量水位提示派发失败，忽略以免影响主链路: groupId={}, maxSeq={}",
                    groupId, maxSeq, exception);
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
        if (ownedExecutor != null) {
            ownedExecutor.shutdown();
        }
    }
}
