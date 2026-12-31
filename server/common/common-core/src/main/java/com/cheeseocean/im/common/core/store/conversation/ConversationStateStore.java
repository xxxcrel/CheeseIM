package com.cheeseocean.im.common.core.store.conversation;

import java.util.ArrayList;
import java.util.LinkedHashMap;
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

    /** 会话热发布进度快照（单调最高已发布 seq 与其绑定的群成员版本；非群会话 version 为 0）。 */
    record PublishedProgress(long seq, long membershipVersion) {
    }

    /** 批量热态推进已读水位输入。 */
    record ReadAdvanceIfPresentInput(
            String userId,
            String conversationId,
            long requestedReadSeq,
            long knownMaxSeq) {
    }

    /** 批量冷态/兜底推进已读水位输入。 */
    record ReadAdvanceOnlyInput(
            String userId,
            String conversationId,
            long requestedReadSeq,
            long knownReadSeq,
            long knownMaxSeq) {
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
     * 当热 {@code r} 字段已存在时在单次 Lua RTT 内原子推进已读水位；冷缺失时返回 {@code null}，
     * 由调用方回源持久层下界后再调用 {@link #advanceReadSeqOnly}。
     */
    default ReadState advanceReadSeqIfPresent(
            String userId,
            String conversationId,
            long requestedReadSeq,
            long knownMaxSeq) {
        return null;
    }

    /**
     * 仅单调推进用户已读水位（不维护个人 {@code maxSeq} / {@code unread}），
     * 供所有会话的已读确认统一使用。
     */
    ReadState advanceReadSeqOnly(
            String userId,
            String conversationId,
            long requestedReadSeq,
            long knownReadSeq,
            long knownMaxSeq);

    /**
     * 批量热态原子推进已读水位，按入参位置一一对应返回；
     * 入参为 {@code null} 或对应热键缺失 {@code r} 字段时该位置返回 {@code null}。
     */
    default List<ReadState> advanceReadSeqIfPresentBatch(List<ReadAdvanceIfPresentInput> inputs) {
        if (inputs == null || inputs.isEmpty()) {
            return List.of();
        }
        List<ReadState> results = new ArrayList<>(inputs.size());
        for (ReadAdvanceIfPresentInput input : inputs) {
            if (input == null) {
                results.add(null);
            } else {
                results.add(advanceReadSeqIfPresent(
                        input.userId(),
                        input.conversationId(),
                        input.requestedReadSeq(),
                        input.knownMaxSeq()));
            }
        }
        return results;
    }

    /**
     * 批量单调推进用户已读水位，按入参位置一一对应返回；
     * 入参为 {@code null} 时该位置返回 {@code null}。
     */
    default List<ReadState> advanceReadSeqOnlyBatch(List<ReadAdvanceOnlyInput> inputs) {
        if (inputs == null || inputs.isEmpty()) {
            return List.of();
        }
        List<ReadState> results = new ArrayList<>(inputs.size());
        for (ReadAdvanceOnlyInput input : inputs) {
            if (input == null) {
                results.add(null);
            } else {
                results.add(advanceReadSeqOnly(
                        input.userId(),
                        input.conversationId(),
                        input.requestedReadSeq(),
                        input.knownReadSeq(),
                        input.knownMaxSeq()));
            }
        }
        return results;
    }
}
