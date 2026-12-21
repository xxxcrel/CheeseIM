package com.cheeseocean.im.common.core.business.repository;

import com.cheeseocean.im.common.api.business.domain.ConversationSequence;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 会话级序列只读诊断与可见下界仓储接口。
 *
 * <p>{@code maxSeq} 表示历史事务已提交的序号上界（只读语义）；所有会话 seq 分配均在
 * {@link com.cheeseocean.im.common.core.history.MessageHistoryRepository#commitBatch} 的历史库本地事务内
 * 通过 {@link com.cheeseocean.im.common.core.store.sequence.conversation.ConversationSeqAllocator} 完成，
 * 禁止再从业务库预留或分配号段。</p>
 *
 * @author xxxcrel
 */
public interface ConversationSequenceRepository {

    /** 查询会话当前已提交最大 seq。 */
    long getMaxSeq(String conversationId);

    /**
     * 批量查询多个会话当前已提交最大 seq，缺失会话不出现在返回 Map 中。
     */
    default Map<String, Long> getMaxSeqBatch(List<String> conversationIds) {
        if (conversationIds == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> result = new LinkedHashMap<>(conversationIds.size());
        for (String conversationId : conversationIds) {
            if (conversationId != null) {
                long maxSeq = getMaxSeq(conversationId);
                if (maxSeq > 0L) {
                    result.put(conversationId, maxSeq);
                }
            }
        }
        return result;
    }

    /** 更新会话当前最小可见 seq。 */
    void setMinSeq(String conversationId, long seq);

    /** 查询会话当前最小可见 seq。 */
    long getMinSeq(String conversationId);

    /** 查询会话序列范围记录，不存在时返回 null。 */
    ConversationSequence find(String conversationId);
}
