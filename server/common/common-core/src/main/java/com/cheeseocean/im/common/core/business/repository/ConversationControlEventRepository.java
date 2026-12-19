package com.cheeseocean.im.common.core.business.repository;

import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 会话控制事件 outbox 的深模块接口。
 *
 * <p>该接口集中稳定游标分配、TTL、领取租约和投递确认；业务模块只追加事件，投递器只领取并确认，
 * 不得自行维护状态或重试字段。
 *
 * @author xxxcrel
 */
public interface ConversationControlEventRepository {

    /**
     * 追加单个待投递控制事件，并填充 cursor、创建时间和初始状态。
     *
     * <p>该入口只接受 eventId 非空、目标不超过 200 且全部属于同一 cursor shard 的事件。
     * 大目标集合必须调用 {@link #appendPartitioned(ConversationControlEvent)}。
     */
    ConversationControlEvent append(ConversationControlEvent event);

    /**
     * 按目标用户所属游标分片和单文档目标上限追加事件。
     *
     * <p>分片 eventId 由逻辑 eventId、shard 和目标摘要确定；相同逻辑事件失败重入只补写缺失分片，
     * 不会重复生成 cursor 或重复插入已成功分片。
     */
    List<ConversationControlEvent> appendPartitioned(ConversationControlEvent event);

    /**
     * 批量追加已满足单分片约束的控制事件，使用 Mongo 无序批写降低高频回执写入放大。
     */
    default List<ConversationControlEvent> appendBatch(List<ConversationControlEvent> events) {
        if (events == null || events.isEmpty()) {
            return List.of();
        }
        List<ConversationControlEvent> result = new ArrayList<>(events.size());
        for (ConversationControlEvent event : events) {
            ConversationControlEvent saved = append(event);
            if (saved != null) {
                result.add(saved);
            }
        }
        return result;
    }

    /**
     * 按用户和稳定游标读取未过期控制事件，结果按 cursor 升序排列。
     */
    List<ConversationControlEvent> findAfter(String targetUserId, long cursor, int limit);

    /**
     * 扫描可领取的未过期事件，包含 PENDING 与领取租约已过期的 CLAIMED 事件。
     *
     * <p>调用方仍须逐条 {@link #claim(String, long)}，以保证多副本投递器间的原子竞争。
     */
    List<ConversationControlEvent> findClaimable(int limit);

    /**
     * 按游标分片范围 {@code [startShardInclusive, endShardExclusive)} 扫描可领取的未过期控制事件，
     * 供多副本投递器按分片桶并发补偿，避免全局单锁串行瓶颈。
     */
    default List<ConversationControlEvent> findClaimableInShardRange(
            int startShardInclusive,
            int endShardExclusive,
            int limit) {
        return findClaimable(limit);
    }

    /** 返回底层控制事件游标分片总数。 */
    default int cursorShardCount() {
        return 64;
    }

    /**
     * 原子领取一个待投递事件；已过期租约可由新的投递器接管。
     *
     * @param claimLeaseMillis 领取租约时长，必须大于零
     */
    Optional<ConversationControlEvent> claim(String eventId, long claimLeaseMillis);

    /**
     * 批量原子领取候选待投递事件，降低高并发控制事件补偿时的逐条 DB 往返开销；
     * 实现方应携带完整分片键（如 {@code cursorShard}）以兼容分片集群。
     *
     * @param candidates       待领取的候选事件（需包含 eventId 与 cursor）
     * @param claimLeaseMillis 领取租约时长，必须大于零
     * @return 成功领取后的事件列表（已填充最新 claimToken、claimExpiresAt 与 deliveryAttempt）
     */
    default List<ConversationControlEvent> claimBatch(
            List<ConversationControlEvent> candidates,
            long claimLeaseMillis) {
        if (candidates == null || candidates.isEmpty() || claimLeaseMillis <= 0L) {
            return List.of();
        }
        List<ConversationControlEvent> claimed = new ArrayList<>(candidates.size());
        for (ConversationControlEvent candidate : candidates) {
            if (candidate == null || candidate.getEventId() == null) {
                continue;
            }
            claim(candidate.getEventId(), claimLeaseMillis).ifPresent(claimed::add);
        }
        return claimed;
    }

    /**
     * 使用 claim 返回的 token 原子确认投递完成，过期领取者不得确认新的领取。
     */
    boolean markDelivered(String eventId, String claimToken);

    /**
     * 批量使用 claimToken 原子确认已领取事件投递完成，并携带完整分片键以兼容分片集群。
     */
    default long markDeliveredBatch(List<ConversationControlEvent> claimedEvents) {
        if (claimedEvents == null || claimedEvents.isEmpty()) {
            return 0L;
        }
        long count = 0L;
        for (ConversationControlEvent event : claimedEvents) {
            if (event == null || event.getEventId() == null || event.getClaimToken() == null) {
                continue;
            }
            if (markDelivered(event.getEventId(), event.getClaimToken())) {
                count++;
            }
        }
        return count;
    }

    /**
     * 在线快路径全目标投递确认后将 PENDING 事件原子标记为 DELIVERED，避免补偿轮询重复投递。
     * 仅作用于仍处于 PENDING 状态的事件，不覆盖已被调度器 CLAIMED 的租约。
     */
    default boolean markDeliveredDirectly(String eventId) {
        return false;
    }

    /**
     * 批量将在线快路径已投递的 PENDING 事件原子标记为 DELIVERED，压缩高并发回执的 Mongo 写往返。
     */
    default long markDeliveredDirectlyBatch(List<String> eventIds) {
        if (eventIds == null || eventIds.isEmpty()) {
            return 0L;
        }
        long count = 0L;
        for (String eventId : eventIds) {
            if (markDeliveredDirectly(eventId)) {
                count++;
            }
        }
        return count;
    }
}
