package com.cheeseocean.im.postmaster.service;

import com.cheeseocean.im.common.core.store.sequence.SequenceRange;
import com.cheeseocean.im.common.core.store.sequence.conversation.ConversationSeqAllocator;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 会话序列号查询与分配门面服务。
 *
 * @author xxxcrel
 */
@Service
public class ConversationSeqService {

    private final ConversationSeqAllocator sequenceAllocator;

    public ConversationSeqService(ConversationSeqAllocator sequenceAllocator) {
        this.sequenceAllocator = sequenceAllocator;
    }

    public long nextSeq(String conversationId) {
        return sequenceAllocator.next(conversationId);
    }

    public SeqBatch allocateBatch(String conversationId, int count) {
        SequenceRange range = sequenceAllocator.allocate(conversationId, count);
        return new SeqBatch(range);
    }

    /**
     * 批量为多个会话申请连续 seq 区间，减少多会话热路径的 Redis 往返次数。
     */
    public Map<String, SeqBatch> allocateBatch(Map<String, Integer> countByConversation) {
        if (countByConversation == null || countByConversation.isEmpty()) {
            return Map.of();
        }
        if (countByConversation.size() == 1) {
            Map.Entry<String, Integer> single = countByConversation.entrySet().iterator().next();
            return Map.of(single.getKey(), allocateBatch(single.getKey(), single.getValue()));
        }
        Map<String, SequenceRange> ranges = sequenceAllocator.allocateBatch(countByConversation);
        Map<String, SeqBatch> batches = new LinkedHashMap<>(ranges.size());
        ranges.forEach((conversationId, range) -> batches.put(conversationId, new SeqBatch(range)));
        return batches;
    }

    public record SeqBatch(SequenceRange range) {
        public long lastMaxSeq() {
            return range.startInclusive() - 1;
        }
        public boolean isNewConversation() {
            return range.startInclusive() == 1L;
        }
    }
}
