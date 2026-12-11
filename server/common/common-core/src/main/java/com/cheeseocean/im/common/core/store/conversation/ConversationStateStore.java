package com.cheeseocean.im.common.core.store.conversation;

import java.util.List;
import java.util.Map;

/**
 * 会话热水位、未读数与同步状态存储端口接口。
 *
 * @author xxxcrel
 */
public interface ConversationStateStore {

    /** 已读状态原子推进结果。 */
    record ReadState(long readSeq, int unread, boolean changed) {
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

    void setUserReadSeq(String userId, String conversationId, long seq);

    Long getUserReadSeq(String userId, String conversationId);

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

    void incrementUnread(String userId, String conversationId);

    int getUnread(String userId, String conversationId);

    /**
     * 读取热未读数；键缺失（冷缓存/过期/重启）返回 {@code null}，与精确未读 {@code 0} 明确区分。
     */
    default Integer getUnreadOrNull(String userId, String conversationId) {
        return null;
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

    void setUnread(String userId, String conversationId, int unreadCount);
}
