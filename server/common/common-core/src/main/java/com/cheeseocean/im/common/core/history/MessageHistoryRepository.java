package com.cheeseocean.im.common.core.history;

import com.cheeseocean.im.common.api.event.HistoryEvent;
import com.cheeseocean.im.common.core.history.model.AttachmentMetadata;
import com.cheeseocean.im.common.core.history.model.MessageBlock;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageMutation;
import com.cheeseocean.im.common.core.history.model.MessageSlot;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 消息历史的唯一持久化入口。
 *
 * <p>postmaster 历史读写与撤回查询均经此接口，业务模块不得直接使用 MongoTemplate。</p>
 *
 * @author xxxcrel
 */
public interface MessageHistoryRepository {

    /**
     * 有界 seq 区间块扫描切片结果；{@code hasMoreBlocks} 精确反映区间内是否仍有未扫描的后续块。
     */
    record BlockRangeSlice(
            List<MessageBlock> blocks,
            boolean hasMoreBlocks) {
    }

    void persist(HistoryEvent event);

    /**
     * 批量持久化多个历史事件；默认逐条委托给 {@link #persist(HistoryEvent)}，
     * 具体存储实现可覆盖此方法合并跨会话 BulkOperations 往返并严格保持先块后映射顺序。
     */
    default void persistBatch(List<HistoryEvent> events) {
        if (events == null || events.isEmpty()) {
            return;
        }
        for (HistoryEvent event : events) {
            if (event != null) {
                persist(event);
            }
        }
    }

    List<MessageBlock> findRecentBlocks(String conversationId, int limit, int maxWindows);

    List<MessageBlock> findBlocksBySeqRange(String conversationId, long beginSeq, long endSeq, int maxBlocks);

    /**
     * 按 seq 区间执行有界块扫描，通过多探测 1 个块判定区间内是否仍有未扫描块。
     */
    default BlockRangeSlice findBlocksSliceBySeqRange(
            String conversationId,
            long beginSeq,
            long endSeq,
            int maxBlocks) {
        List<MessageBlock> blocks = findBlocksBySeqRange(conversationId, beginSeq, endSeq, maxBlocks);
        return new BlockRangeSlice(blocks == null ? List.of() : blocks, false);
    }

    MessageSlot findSlot(String conversationId, long seq);

    AttachmentMetadata findAttachmentMetadata(String attachmentId);

    List<MessageMutation> findRevokedMutations(List<String> serverMsgIds);

    MessageIdMapping findMappingByServerMessageId(String serverMsgId);

    /**
     * 按 {@code (conversationId, senderId, clientMsgId)} 查询消息映射；兼容旧版无 senderId 的遗留文档但不跨发送者复用。
     */
    default MessageIdMapping findMappingByClientMessageId(
            String conversationId,
            String senderId,
            String clientMsgId) {
        return null;
    }

    /**
     * 批量按 {@code serverMsgId} 查询已持久化映射，用于 Redis ingress inbox 过期后恢复稳定 seq。
     */
    default Map<String, MessageIdMapping> findMappingsByServerMessageIds(Collection<String> serverMsgIds) {
        return Map.of();
    }

    /**
     * 批量检查指定会话中已落盘到 {@code message_block} 的 seq 集合。
     */
    default Set<Long> findExistingSeqs(String conversationId, Collection<Long> seqs) {
        return Set.of();
    }

    /**
     * 统计 {@code (afterSeq, upToSeq]} 内对 {@code readerUserId} 有效的未读收件消息数
     *（排除自身发送、明确不计未读与已撤回消息，且不计 seq 空洞）。
     */
    default long countUnreadMessages(String conversationId, String readerUserId, long afterSeq, long upToSeq) {
        return 0L;
    }

    MessageMutation findMutationById(String mutationId);

    MessageMutation upsertMutation(MessageMutation mutation);

    List<MessageMutation> findMutationsAfter(
            String conversationId,
            Instant afterCreatedAt,
            String afterMutationId,
            int limit);
}
