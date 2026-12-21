package com.cheeseocean.im.common.core.store.sequence.conversation;

import com.cheeseocean.im.common.core.store.sequence.SequenceRange;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 会话消息 seq 无状态领域计算器。
 *
 * <p>仅负责在历史存储本地事务持锁后，依据已锁定的已提交上界与新身份数量计算各会话本次分配区间、
 * 按首次出现顺序执行批内去重分配并校验 {@code long} 上界溢出；锁管理、序列持久化与历史原子提交均由
 * {@link com.cheeseocean.im.common.core.history.MessageHistoryRepository#commitBatch} 所属历史适配器完成。</p>
 *
 * <p>允许空洞，严禁重复或回退。</p>
 *
 * @author xxxcrel
 */
public class ConversationSeqAllocator {

    /**
     * 批内待分号的规范身份条目，按原始输入顺序构造。
     */
    public record BatchAllocationItem(String conversationId, String identityKey) {

        public BatchAllocationItem {
            if (conversationId == null || conversationId.isBlank()) {
                throw new IllegalArgumentException("conversationId must not be blank");
            }
            if (identityKey == null || identityKey.isBlank()) {
                throw new IllegalArgumentException("identityKey must not be blank");
            }
        }
    }

    /**
     * 事务锁内批量分号规划结果。
     */
    public record BatchAllocationPlan(
            Map<String, SequenceRange> rangesByConversation,
            Map<String, Long> newMaxSeqByConversation,
            Map<BatchAllocationItem, Long> assignedSeqByItem) {

        public BatchAllocationPlan {
            rangesByConversation = rangesByConversation == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(rangesByConversation));
            newMaxSeqByConversation = newMaxSeqByConversation == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(newMaxSeqByConversation));
            assignedSeqByItem = assignedSeqByItem == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(assignedSeqByItem));
        }
    }

    /**
     * 构造无状态会话 seq 计算器。
     */
    public ConversationSeqAllocator() {
    }

    /**
     * 根据历史事务已锁定的已提交上界计算单会话本次连续分配区间。
     *
     * @param conversationId        规范会话标识
     * @param lockedCommittedMaxSeq 历史事务行锁内读取的已提交最大 seq（未建行时为 {@code 0}）
     * @param newIdentityCount      本次需要新分号的不重复消息身份数（必须为正数）
     * @return 本次分配的闭区间 {@code [lockedCommittedMaxSeq + 1, lockedCommittedMaxSeq + newIdentityCount]}
     */
    public SequenceRange allocateLocked(
            String conversationId,
            long lockedCommittedMaxSeq,
            int newIdentityCount) {
        if (conversationId == null || conversationId.isBlank()) {
            throw new IllegalArgumentException("conversationId must not be blank");
        }
        if (lockedCommittedMaxSeq < 0L) {
            throw new IllegalArgumentException("lockedCommittedMaxSeq must be non-negative for " + conversationId);
        }
        if (newIdentityCount <= 0) {
            throw new IllegalArgumentException("newIdentityCount must be positive for " + conversationId);
        }
        if (lockedCommittedMaxSeq > Long.MAX_VALUE - newIdentityCount) {
            throw new ArithmeticException("Conversation seq overflow for " + conversationId);
        }
        return new SequenceRange(
                lockedCommittedMaxSeq + 1L,
                lockedCommittedMaxSeq + newIdentityCount);
    }

    /**
     * 根据历史事务已锁定的各会话上界批量计算分配区间，保留入参会话迭代顺序并跳过新增数为 {@code 0} 的会话。
     *
     * @param lockedMaxSeqByConversation    事务锁内读取的各会话已提交最大 seq
     * @param newIdentityCountByConversation 各会话本次需要新分号的不重复消息身份数
     * @return 按输入会话顺序排列的分配区间映射；无任何新增身份时返回空映射
     */
    public Map<String, SequenceRange> allocateLockedBatch(
            Map<String, Long> lockedMaxSeqByConversation,
            Map<String, Integer> newIdentityCountByConversation) {
        if (newIdentityCountByConversation == null || newIdentityCountByConversation.isEmpty()) {
            return Map.of();
        }
        Map<String, SequenceRange> ranges = new LinkedHashMap<>(newIdentityCountByConversation.size());
        for (Map.Entry<String, Integer> entry : newIdentityCountByConversation.entrySet()) {
            String conversationId = entry.getKey();
            if (conversationId == null || conversationId.isBlank()) {
                throw new IllegalArgumentException("conversationId must not be blank");
            }
            Integer count = entry.getValue();
            if (count == null || count < 0) {
                throw new IllegalArgumentException("newIdentityCount must be non-negative for " + conversationId);
            }
            if (count == 0) {
                continue;
            }
            Long lockedMax = lockedMaxSeqByConversation == null ? null : lockedMaxSeqByConversation.get(conversationId);
            if (lockedMax == null || lockedMax < 0L) {
                throw new IllegalArgumentException(
                        "lockedCommittedMaxSeq missing or negative for " + conversationId);
            }
            ranges.put(conversationId, allocateLocked(conversationId, lockedMax, count));
        }
        return ranges.isEmpty() ? Map.of() : Collections.unmodifiableMap(ranges);
    }

    /**
     * 按原始输入顺序对尚未落盘的新候选身份执行批内去重与连续分号规划。
     *
     * @param lockedMaxSeqByConversation 事务锁内读取的各会话已提交最大 seq
     * @param newCandidatesInOrder       按原始输入顺序排列的新候选身份列表
     * @return 包含区间、更新后上界与每个去重身份对应 seq 的分配规划
     */
    public BatchAllocationPlan assignBatchSeqs(
            Map<String, Long> lockedMaxSeqByConversation,
            List<BatchAllocationItem> newCandidatesInOrder) {
        if (newCandidatesInOrder == null || newCandidatesInOrder.isEmpty()) {
            return new BatchAllocationPlan(Map.of(), Map.of(), Map.of());
        }
        Set<BatchAllocationItem> uniqueItems = new LinkedHashSet<>(newCandidatesInOrder.size());
        for (BatchAllocationItem item : newCandidatesInOrder) {
            if (item == null) {
                throw new IllegalArgumentException("batch allocation item must not be null");
            }
            uniqueItems.add(item);
        }
        Map<String, Integer> countsByConversation = new LinkedHashMap<>();
        for (BatchAllocationItem item : uniqueItems) {
            countsByConversation.merge(item.conversationId(), 1, Integer::sum);
        }
        Map<String, SequenceRange> ranges = allocateLockedBatch(lockedMaxSeqByConversation, countsByConversation);
        Map<String, Long> nextSeqByConversation = new LinkedHashMap<>(ranges.size());
        Map<String, Long> newMaxSeqByConversation = new LinkedHashMap<>(ranges.size());
        for (Map.Entry<String, SequenceRange> entry : ranges.entrySet()) {
            nextSeqByConversation.put(entry.getKey(), entry.getValue().startInclusive());
            newMaxSeqByConversation.put(entry.getKey(), entry.getValue().endInclusive());
        }
        Map<BatchAllocationItem, Long> assignedSeqByItem = new LinkedHashMap<>(uniqueItems.size());
        for (BatchAllocationItem item : uniqueItems) {
            long seq = nextSeqByConversation.get(item.conversationId());
            assignedSeqByItem.put(item, seq);
            nextSeqByConversation.put(item.conversationId(), seq + 1L);
        }
        return new BatchAllocationPlan(ranges, newMaxSeqByConversation, assignedSeqByItem);
    }
}
