package com.cheeseocean.im.common.core.history;

import com.cheeseocean.im.common.api.event.HistoryEvent;
import com.cheeseocean.im.common.core.history.model.AttachmentMetadata;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageMutation;
import com.cheeseocean.im.common.core.history.model.MessageSlot;

import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 消息历史的唯一持久化入口。
 *
 * <p>端口面向消息槽位（{@link MessageSlot}）而非具体存储物理布局；
 * Mongo 分块或关系型按行分区均封装在各自 {@code storage-history*} adapter 内部。</p>
 *
 * @author xxxcrel
 */
public interface MessageHistoryRepository {

    /**
     * 有界 seq 区间消息分页切片。
     *
     * <p>{@code coveredEndSeq} 表示本次受限扫描实际已覆盖到的最高 seq；
     * {@code completed} 为 {@code false} 时调用方可从 {@code coveredEndSeq + 1} 续拉；
     * {@code scannedUnits} 记录底层扫描单元数（如 Mongo 扫描块数或关系库分页次数）。</p>
     */
    record MessageRangeSlice(
            List<MessageSlot> messages,
            long coveredEndSeq,
            boolean completed,
            int scannedUnits) {
    }

    void persist(HistoryEvent event);

    /**
     * 批量持久化多个历史事件；默认逐条委托给 {@link #persist(HistoryEvent)}，
     * 具体存储实现可覆盖此方法合并跨会话批量写往返并保持幂等语义。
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

    /**
     * 读取会话最近最多 {@code limit} 条消息槽位，按 {@code seq} 降序返回。
     */
    List<MessageSlot> findRecentMessages(String conversationId, int limit);

    /**
     * 按 {@code [beginSeq, endSeq]} 区间执行有界升序分页扫描，最多返回 {@code limit} 条消息槽位。
     */
    MessageRangeSlice findMessagesBySeqRange(
            String conversationId,
            long beginSeq,
            long endSeq,
            int limit);

    MessageSlot findSlot(String conversationId, long seq);

    AttachmentMetadata findAttachmentMetadata(String attachmentId);

    /**
     * 批量按 {@code attachmentId} 查询附件元数据；存储实现可覆盖为单次批量点查。
     */
    default Map<String, AttachmentMetadata> findAttachmentMetadataBatch(Collection<String> attachmentIds) {
        if (attachmentIds == null || attachmentIds.isEmpty()) {
            return Map.of();
        }
        Map<String, AttachmentMetadata> results = new LinkedHashMap<>();
        for (String id : attachmentIds) {
            if (id == null || id.isBlank()) {
                continue;
            }
            AttachmentMetadata meta = findAttachmentMetadata(id);
            if (meta != null && meta.getId() != null) {
                results.put(meta.getId(), meta);
            }
        }
        return results;
    }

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
     * 批量检查指定会话中已落盘历史消息的 seq 集合。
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
