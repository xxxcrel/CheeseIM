package com.cheeseocean.im.common.core.store.conversation;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 会话热水位、未读数与同步状态存储端口接口。
 *
 * @author xxxcrel
 */
public interface ConversationStateStore {

    /** 单聊会话参与者视图已确认就绪的标准标记值。 */
    String VIEW_READY_VALUE = "R";
    /** 普通群按成员版本确认就绪的标记前缀（格式 {@code R:<membershipVersion>}）。 */
    String VIEW_READY_GROUP_PREFIX = "R:";
    /** 删除事务进行中预占位令牌前缀（禁止并发 ensure 写入就绪态）。 */
    String VIEW_DELETE_PENDING_PREFIX = "DEL:";
    /** 删除事务提交后的失效令牌前缀。 */
    String VIEW_DELETED_PREFIX = "D:";
    /** 冷未命中核验探针令牌前缀（消除失效令牌淘汰后的 null->R ABA 风险）。 */
    String VIEW_PENDING_PROBE_PREFIX = "P:";

    /** 构造普通群指定成员版本的视图就绪标记值（{@code R:<membershipVersion>}）。 */
    static String groupViewReadyValue(long membershipVersion) {
        if (membershipVersion <= 0L) {
            throw new IllegalArgumentException("membershipVersion must be positive: " + membershipVersion);
        }
        return VIEW_READY_GROUP_PREFIX + membershipVersion;
    }

    /** 批量 CAS 写入会话视图就绪标记的入参项。 */
    record ViewReadyCasUpdate(
            String conversationId,
            String expectedToken,
            String readyValue) {
    }

    /** 已读状态原子推进结果。 */
    record ReadState(long readSeq, int unread, boolean changed) {
    }

    /** 会话热发布进度快照（单调最高已发布 seq 与其绑定的群成员版本；非群会话 version 为 0）。 */
    record PublishedProgress(long seq, long membershipVersion) {
    }

    /** 批量推进用户会话最大序号与未读增量的入参项；携带 {@code unreadSeqs} 时按 seq 去重避免部分批重放重复计数。 */
    record UserMaxSeqAdvance(
            String userId,
            String conversationId,
            long maxSeq,
            int unreadDelta,
            long minBatchSeq,
            List<Long> unreadSeqs) {

        public UserMaxSeqAdvance {
            unreadSeqs = unreadSeqs == null ? List.of() : List.copyOf(unreadSeqs);
        }

        public UserMaxSeqAdvance(String userId, String conversationId, long maxSeq, int unreadDelta) {
            this(userId, conversationId, maxSeq, unreadDelta, 0L, List.of());
        }
    }

    void setConversationMaxSeq(String conversationId, long seq);

    /**
     * 批量更新多个会话的最大序号；默认逐条回退，Redis 实现走集群安全批量写。
     */
    default void setConversationMaxSeqBatch(Map<String, Long> maxSeqByConversation) {
        if (maxSeqByConversation == null || maxSeqByConversation.isEmpty()) {
            return;
        }
        for (Map.Entry<String, Long> entry : maxSeqByConversation.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                setConversationMaxSeq(entry.getKey(), entry.getValue());
            }
        }
    }

    Long getConversationMaxSeq(String conversationId);

    /**
     * 单调推进会话已发布进度（同时记录群成员版本，供超级群按成员区间校验热进度归属）。
     */
    default void advanceConversationPublished(String conversationId, long seq, long membershipVersion) {
        setConversationMaxSeq(conversationId, seq);
    }

    /**
     * 批量单调推进多个会话已发布进度。
     */
    default void advanceConversationPublishedBatch(Map<String, PublishedProgress> publishedByConversation) {
        if (publishedByConversation == null || publishedByConversation.isEmpty()) {
            return;
        }
        Map<String, Long> maxSeqs = new LinkedHashMap<>(publishedByConversation.size());
        for (Map.Entry<String, PublishedProgress> entry : publishedByConversation.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null && entry.getValue().seq() > 0L) {
                maxSeqs.put(entry.getKey(), entry.getValue().seq());
            }
        }
        if (!maxSeqs.isEmpty()) {
            setConversationMaxSeqBatch(maxSeqs);
        }
    }

    /**
     * 查询会话热发布进度；无版本记录时回退读取 {@link #getConversationMaxSeq(String)}（version 为 0）。
     */
    default PublishedProgress getConversationPublished(String conversationId) {
        Long seq = getConversationMaxSeq(conversationId);
        return seq != null && seq > 0L ? new PublishedProgress(seq, 0L) : null;
    }

    /**
     * 批量查询多个会话热发布进度；无版本记录的会话回退读取 {@link #getConversationMaxSeqBatch(List)}。
     */
    default Map<String, PublishedProgress> getConversationPublishedBatch(List<String> conversationIds) {
        if (conversationIds == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> maxSeqs = getConversationMaxSeqBatch(conversationIds);
        if (maxSeqs == null || maxSeqs.isEmpty()) {
            return Map.of();
        }
        Map<String, PublishedProgress> result = new LinkedHashMap<>(maxSeqs.size());
        for (Map.Entry<String, Long> entry : maxSeqs.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null && entry.getValue() > 0L) {
                result.put(entry.getKey(), new PublishedProgress(entry.getValue(), 0L));
            }
        }
        return result;
    }

    /**
     * 单调推进多个会话的已持久化历史 seq 水位（仅当新 seq 大于当前值时推进）。
     */
    default void advanceConversationDurableSeqBatch(Map<String, Long> durableSeqByConversation) {
    }

    /**
     * 查询会话当前已持久化落库的最大 seq；未记录时返回 null。
     */
    default Long getConversationDurableSeq(String conversationId) {
        return null;
    }

    /**
     * 登记已提交至 HISTORY 队列、承诺持久化但尚未落库的 seq 集合，用于将未使用空号与在途未落盘缺口严格分离。
     */
    default void registerPendingHistorySeqsBatch(Map<String, List<Long>> seqsByConversation) {
    }

    /**
     * 在历史落库提交后移除对应已持久化 seq，推进连续安全历史前沿。
     */
    default void completePendingHistorySeqsBatch(Map<String, List<Long>> seqsByConversation) {
    }

    /**
     * 查询会话当前仍未落盘的最小承诺历史 seq；无在途缺口或不可用时返回 {@code null}。
     */
    default Long getMinPendingHistorySeq(String conversationId) {
        return null;
    }

    /**
     * 批量查询多个会话已持久化落库的最大 seq；缺失会话不出现在返回 Map 中。
     */
    default Map<String, Long> getConversationDurableSeqBatch(List<String> conversationIds) {
        if (conversationIds == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> result = new LinkedHashMap<>(conversationIds.size());
        for (String conversationId : conversationIds) {
            if (conversationId != null) {
                Long durable = getConversationDurableSeq(conversationId);
                if (durable != null && durable > 0L) {
                    result.put(conversationId, durable);
                }
            }
        }
        return result;
    }

    /**
     * 批量查询多个会话的最大序号；默认逐条回退，Redis 实现走集群安全跨槽并发批量读。
     */
    default Map<String, Long> getConversationMaxSeqBatch(List<String> conversationIds) {
        if (conversationIds == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> result = new LinkedHashMap<>(conversationIds.size());
        for (String conversationId : conversationIds) {
            if (conversationId != null) {
                Long value = getConversationMaxSeq(conversationId);
                if (value != null) {
                    result.put(conversationId, value);
                }
            }
        }
        return result;
    }

    void setUserMaxSeq(String userId, String conversationId, long seq);

    /** 原子推进用户 maxSeq，并按本批真实接收消息数增加未读。 */
    void advanceUserMaxSeq(String userId, String conversationId, long maxSeq, int unreadDelta);

    /**
     * 按本批精确未读消息 seq 集合原子推进用户 maxSeq 与热未读数。
     *
     * <p>仅对大于当前 {@code uc:max} 的 seq 计数，避免部分批次重放重复累加；
     * 热未读键缺失且非首个会话批次（{@code minBatchSeq > 1}）时不凭空从 0 累加，留待读路径从持久化历史冷恢复。</p>
     */
    default void advanceUserMaxSeq(
            String userId,
            String conversationId,
            long maxSeq,
            long minBatchSeq,
            List<Long> unreadSeqs) {
        advanceUserMaxSeq(userId, conversationId, maxSeq, unreadSeqs == null ? 0 : unreadSeqs.size());
    }

    /**
     * 批量原子推进多个用户的 maxSeq 与未读增量。
     *
     * <p>群消息扇出时避免按成员逐个串行往返；默认逐条回退，Redis 实现走集群安全批量 EVALSHA。</p>
     */
    default void advanceUserMaxSeqBatch(List<UserMaxSeqAdvance> updates) {
        if (updates == null || updates.isEmpty()) {
            return;
        }
        for (UserMaxSeqAdvance update : updates) {
            if (update != null) {
                if (update.minBatchSeq() > 0L) {
                    advanceUserMaxSeq(
                            update.userId(),
                            update.conversationId(),
                            update.maxSeq(),
                            update.minBatchSeq(),
                            update.unreadSeqs());
                } else {
                    advanceUserMaxSeq(
                            update.userId(),
                            update.conversationId(),
                            update.maxSeq(),
                            update.unreadDelta());
                }
            }
        }
    }

    Long getUserMaxSeq(String userId, String conversationId);

    /**
     * 批量查询单用户在多个会话中的热 maxSeq，缺失会话不出现在返回 Map 中。
     */
    default Map<String, Long> getUserMaxSeqBatch(String userId, List<String> conversationIds) {
        if (userId == null || conversationIds == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> result = new LinkedHashMap<>(conversationIds.size());
        for (String conversationId : conversationIds) {
            if (conversationId != null) {
                Long value = getUserMaxSeq(userId, conversationId);
                if (value != null) {
                    result.put(conversationId, value);
                }
            }
        }
        return result;
    }

    void setUserReadSeq(String userId, String conversationId, long seq);

    Long getUserReadSeq(String userId, String conversationId);

    /**
     * 批量查询单用户在多个会话中的热 readSeq，缺失会话不出现在返回 Map 中。
     */
    default Map<String, Long> getUserReadSeqBatch(String userId, List<String> conversationIds) {
        if (userId == null || conversationIds == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> result = new LinkedHashMap<>(conversationIds.size());
        for (String conversationId : conversationIds) {
            if (conversationId != null) {
                Long value = getUserReadSeq(userId, conversationId);
                if (value != null) {
                    result.put(conversationId, value);
                }
            }
        }
        return result;
    }

    /**
     * 原子推进用户已读水位并维护未读热状态。
     *
     * <p>{@code knownReadSeq} 与 {@code knownMaxSeq} 用于热状态缺失时从持久层引导状态；
     * 实现必须保证已读水位不回退，且乱序旧 ACK 不得用 {@code maxSeq - readSeq} 覆盖已有精确未读数。</p>
     */
    ReadState advanceReadState(
            String userId,
            String conversationId,
            long requestedReadSeq,
            long knownReadSeq,
            long knownMaxSeq);

    /**
     * 使用精确历史未读数原子推进用户已读水位。
     *
     * <p>当 {@code exactUnreadAfterRead != null} 且推进期间 {@code uc:max} 未被并发新消息推进超过
     * {@code knownMaxSeq} 时写入该精确值；若并发有新消息到达则失效热未读键等待精确冷恢复。</p>
     */
    default ReadState advanceReadState(
            String userId,
            String conversationId,
            long requestedReadSeq,
            long knownReadSeq,
            long knownMaxSeq,
            Integer exactUnreadAfterRead) {
        return advanceReadState(userId, conversationId, requestedReadSeq, knownReadSeq, knownMaxSeq);
    }

    /**
     * 仅单调推进用户已读水位（不写入或依赖个人 {@code uc:max} / {@code uc:unread}，并清理残留个人键），
     * 专供超级群读扩散已读确认使用，防止旧个人缓存截断群进度。
     */
    default ReadState advanceReadSeqOnly(
            String userId,
            String conversationId,
            long requestedReadSeq,
            long knownReadSeq,
            long knownMaxSeq) {
        return advanceReadState(userId, conversationId, requestedReadSeq, knownReadSeq, knownMaxSeq);
    }

    void incrementUnread(String userId, String conversationId);

    int getUnread(String userId, String conversationId);

    /**
     * 读取热未读数；键缺失（冷缓存/过期/重启）返回 {@code null}，与精确未读 {@code 0} 明确区分。
     */
    default Integer getUnreadOrNull(String userId, String conversationId) {
        return null;
    }

    /**
     * 批量读取单用户在多个会话中的热未读数；键缺失不出现在返回 Map 中，与精确未读 {@code 0} 明确区分。
     */
    default Map<String, Integer> getUnreadOrNullBatch(String userId, List<String> conversationIds) {
        if (userId == null || conversationIds == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        Map<String, Integer> result = new LinkedHashMap<>(conversationIds.size());
        for (String conversationId : conversationIds) {
            if (conversationId != null) {
                Integer value = getUnreadOrNull(userId, conversationId);
                if (value != null) {
                    result.put(conversationId, value);
                }
            }
        }
        return result;
    }

    /**
     * 在当前热水位未超过 {@code expectedMaxSeq}/{@code expectedReadSeq} 时回填冷恢复得到的精确未读数。
     */
    default void warmUnreadState(
            String userId,
            String conversationId,
            long expectedMaxSeq,
            long expectedReadSeq,
            int exactUnread) {
    }

    /** 主动失效热未读缓存键，迫使下次读取按持久化历史重新统计。 */
    default void invalidateUnread(String userId, String conversationId) {
    }

    /** 批量失效同一会话下多个用户的热未读缓存键，减少大群撤回场景的逐键 Redis 往返。 */
    default void invalidateUnreadBatch(Collection<String> userIds, String conversationId) {
        if (userIds == null || userIds.isEmpty() || conversationId == null || conversationId.isBlank()) {
            return;
        }
        for (String userId : userIds) {
            if (userId != null && !userId.isBlank()) {
                invalidateUnread(userId, conversationId);
            }
        }
    }

    void setUnread(String userId, String conversationId, int unreadCount);

    /**
     * 查询会话视图就绪令牌：单聊 {@link #VIEW_READY_VALUE}、普通群 {@code R:<membershipVersion>}
     * 表示对应视图已就绪；{@code null}、{@code P:*}、{@code DEL:*} 或 {@code D:*} 表示需要经 {@code postbook} 核验补建。
     */
    default String getConversationViewReadyToken(String conversationId) {
        return null;
    }

    /**
     * 批量查询多个会话的视图就绪令牌；缺失键不出现在返回 Map 中。
     */
    default Map<String, String> getConversationViewReadyTokens(Collection<String> conversationIds) {
        if (conversationIds == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        Map<String, String> result = new LinkedHashMap<>(conversationIds.size());
        for (String conversationId : conversationIds) {
            if (conversationId != null && !conversationId.isBlank()) {
                String token = getConversationViewReadyToken(conversationId);
                if (token != null) {
                    result.put(conversationId, token);
                }
            }
        }
        return result;
    }

    /**
     * 冷未命中时原子占位非空探针令牌 {@code P:<uuid>} 并返回键中实际令牌（若已有值则原样返回），
     * 确保后续 CAS 始终携带非空期望令牌，消除失效令牌被淘汰后延迟 CAS 引发的 ABA 风险。
     */
    default String claimConversationViewProbeTokenIfAbsent(String conversationId) {
        return getConversationViewReadyToken(conversationId);
    }

    /**
     * 批量为冷未命中会话原子占位非空探针令牌。
     */
    default Map<String, String> claimConversationViewProbeTokensIfAbsent(Collection<String> conversationIds) {
        if (conversationIds == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        Map<String, String> result = new LinkedHashMap<>(conversationIds.size());
        for (String conversationId : conversationIds) {
            if (conversationId != null && !conversationId.isBlank()) {
                String token = claimConversationViewProbeTokenIfAbsent(conversationId);
                if (token != null) {
                    result.put(conversationId, token);
                }
            }
        }
        return result;
    }

    /**
     * 仅在当前令牌等于 {@code expectedToken}、非 {@code DEL:*} 删除进行态且不降级群成员版本时，
     * 原子写入指定就绪标记（单聊 {@link #VIEW_READY_VALUE} / 普通群 {@code R:<membershipVersion>}）。
     */
    default boolean markConversationViewReadyIfUnchanged(
            String conversationId,
            String expectedToken,
            String readyValue) {
        return false;
    }

    /**
     * 单聊便捷重载：按期望令牌 CAS 写入 {@link #VIEW_READY_VALUE}。
     */
    default boolean markConversationViewReadyIfUnchanged(String conversationId, String expectedToken) {
        return markConversationViewReadyIfUnchanged(conversationId, expectedToken, VIEW_READY_VALUE);
    }

    /**
     * 批量按期望令牌与目标就绪值 CAS 写入多个会话的视图就绪标记。
     */
    default void markConversationViewsReadyIfUnchanged(List<ViewReadyCasUpdate> updates) {
        if (updates == null || updates.isEmpty()) {
            return;
        }
        for (ViewReadyCasUpdate update : updates) {
            if (update != null && update.conversationId() != null && !update.conversationId().isBlank()) {
                markConversationViewReadyIfUnchanged(
                        update.conversationId(), update.expectedToken(), update.readyValue());
            }
        }
    }

    /**
     * 删除事务开始前预写短 TTL 删除进行中令牌 {@code DEL:<uuid>}，
     * 阻止删除期间并发 ensure 写回就绪标记并消除提交后进程崩溃留存陈旧 {@code R} 的窗口。
     */
    default void markConversationViewDeletePending(String conversationId) {
    }

    /**
     * 删除会话提交后写入唯一失效令牌 {@code D:<uuid>}，
     * 解除删除进行中阻断并促使删后新消息核验补建缺失侧。
     */
    default void invalidateConversationViewReady(String conversationId) {
    }
}
