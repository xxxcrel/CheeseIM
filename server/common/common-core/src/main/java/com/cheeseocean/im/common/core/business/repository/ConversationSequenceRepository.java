package com.cheeseocean.im.common.core.business.repository;

import com.cheeseocean.im.common.api.business.domain.ConversationSequence;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 会话级序列范围仓储抽象接口。
 *
 * <p>用于维护会话全局消息序列分配与可见下界。
 *
 * @author xxxcrel
 */
public interface ConversationSequenceRepository {

    /**
     * 为会话分配一段连续 seq，返回分配前的起始 seq。
     */
    long allocate(String conversationId, long size);

    /** 更新会话当前最大 seq。 */
    void setMaxSeq(String conversationId, long seq);

    /** 查询会话当前最大 seq。 */
    long getMaxSeq(String conversationId);

    /**
     * 批量查询多个会话当前最大 seq，缺失会话不出现在返回 Map 中。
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

    /** 更新会话当前最小 seq。 */
    void setMinSeq(String conversationId, long seq);

    /** 查询会话当前最小 seq。 */
    long getMinSeq(String conversationId);

    /** 查询会话范围记录，不存在时返回 null。 */
    ConversationSequence find(String conversationId);
}
