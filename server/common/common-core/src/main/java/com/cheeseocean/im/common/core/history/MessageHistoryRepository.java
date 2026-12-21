package com.cheeseocean.im.common.core.history;

import com.cheeseocean.im.common.api.dto.conversation.MemberVersionRange;
import com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest;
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
     * 在清空下界（{@code seq > minSeq}）与群成员可见版本区间约束下读取最近最多 {@code limit} 条消息槽位。
     */
    default List<MessageSlot> findRecentMessages(
            String conversationId,
            int limit,
            long minSeq,
            List<MemberVersionRange> visibleVersionRanges) {
        if (minSeq <= 0L && visibleVersionRanges == null) {
            return findRecentMessages(conversationId, limit);
        }
        if (visibleVersionRanges != null && visibleVersionRanges.isEmpty()) {
            return List.of();
        }
        List<MessageSlot> raw = findRecentMessages(conversationId, limit);
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        return raw.stream()
                .filter(slot -> slot != null && slot.getSeq() != null && slot.getSeq() > minSeq)
                .filter(slot -> visibleVersionRanges == null
                        || MemberVersionRange.anyContains(visibleVersionRanges, slot.getMembershipVersion()))
                .toList();
    }

    /**
     * 按 {@code [beginSeq, endSeq]} 区间执行有界升序分页扫描，最多返回 {@code limit} 条消息槽位。
     */
    MessageRangeSlice findMessagesBySeqRange(
            String conversationId,
            long beginSeq,
            long endSeq,
            int limit);

    /**
     * 按 {@code [beginSeq, endSeq]} 与群成员可见版本区间执行有界升序分页扫描。
     *
     * <p>{@code visibleVersionRanges == null} 时不限制成员版本；空列表直接 fail-closed 返回空切片。</p>
     */
    default MessageRangeSlice findMessagesBySeqRange(
            String conversationId,
            long beginSeq,
            long endSeq,
            int limit,
            List<MemberVersionRange> visibleVersionRanges) {
        if (visibleVersionRanges == null) {
            return findMessagesBySeqRange(conversationId, beginSeq, endSeq, limit);
        }
        if (visibleVersionRanges.isEmpty()) {
            return new MessageRangeSlice(List.of(), Math.max(0L, endSeq), true, 0);
        }
        MessageRangeSlice raw = findMessagesBySeqRange(conversationId, beginSeq, endSeq, limit);
        if (raw == null) {
            return null;
        }
        List<MessageSlot> filtered = raw.messages() == null
                ? List.of()
                : raw.messages().stream()
                .filter(slot -> slot != null
                        && MemberVersionRange.anyContains(visibleVersionRanges, slot.getMembershipVersion()))
                .toList();
        return new MessageRangeSlice(filtered, raw.coveredEndSeq(), raw.completed(), raw.scannedUnits());
    }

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
     * 规范业务消息唯一身份三元组（{@code conversationId + senderId + clientMsgId}）。
     */
    record ClientMessageIdentity(String conversationId, String senderId, String clientMsgId) {
    }

    /**
     * 会话历史槽位复合定位键（{@code conversationId + seq}）。
     */
    record ConversationSeqKey(String conversationId, long seq) {
    }

    /**
     * 批量按规范业务身份三元组查询已持久化映射，用于入站分配 seq 前的幂等恢复与冲突校验。
     */
    default Map<ClientMessageIdentity, MessageIdMapping> findMappingsByClientIdentities(
            Collection<ClientMessageIdentity> identities) {
        if (identities == null || identities.isEmpty()) {
            return Map.of();
        }
        Map<ClientMessageIdentity, MessageIdMapping> results = new LinkedHashMap<>();
        for (ClientMessageIdentity id : identities) {
            if (id == null || id.conversationId() == null || id.conversationId().isBlank()
                    || id.senderId() == null || id.senderId().isBlank()
                    || id.clientMsgId() == null || id.clientMsgId().isBlank()) {
                continue;
            }
            MessageIdMapping mapping = findMappingByClientMessageId(
                    id.conversationId(), id.senderId(), id.clientMsgId());
            if (mapping != null) {
                results.put(id, mapping);
            }
        }
        return results;
    }

    /**
     * 批量按 {@code (conversationId, seq)} 查询已持久化消息槽位，用于重放载荷冲突比对。
     */
    default Map<ConversationSeqKey, MessageSlot> findSlotsBatch(Collection<ConversationSeqKey> keys) {
        if (keys == null || keys.isEmpty()) {
            return Map.of();
        }
        Map<ConversationSeqKey, MessageSlot> results = new LinkedHashMap<>();
        for (ConversationSeqKey key : keys) {
            if (key == null || key.conversationId() == null || key.conversationId().isBlank() || key.seq() <= 0L) {
                continue;
            }
            MessageSlot slot = findSlot(key.conversationId(), key.seq());
            if (slot != null) {
                results.put(key, slot);
            }
        }
        return results;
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

    /**
     * 在给定群成员可见版本区间内统计 {@code (afterSeq, upToSeq]} 真实未读收件消息数。
     */
    default long countUnreadMessages(
            String conversationId,
            String readerUserId,
            long afterSeq,
            long upToSeq,
            List<MemberVersionRange> visibleVersionRanges) {
        if (visibleVersionRanges == null) {
            return countUnreadMessages(conversationId, readerUserId, afterSeq, upToSeq);
        }
        if (visibleVersionRanges.isEmpty()) {
            return 0L;
        }
        return countUnreadMessages(conversationId, readerUserId, afterSeq, upToSeq);
    }

    /**
     * 批量统计 {@code readerUserId} 在多个会话 {@code (beginSeq, endSeq]} 区间内的真实未读收件消息数；
     * 关系型存储可覆写为单次范围集合聚合 SQL，降低冷缓存未读回源的数据库往返次数。
     */
    default Map<String, Long> countUnreadMessagesBatch(String readerUserId, List<SeqRangeRequest> ranges) {
        if (readerUserId == null || readerUserId.isBlank() || ranges == null || ranges.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> results = new LinkedHashMap<>(ranges.size());
        for (SeqRangeRequest range : ranges) {
            if (range == null || range.getConversationId() == null || range.getConversationId().isBlank()) {
                continue;
            }
            long count = countUnreadMessages(
                    range.getConversationId(),
                    readerUserId,
                    range.getBeginSeq(),
                    range.getEndSeq(),
                    range.getVisibleVersionRanges());
            results.put(range.getConversationId(), Math.max(0L, count));
        }
        return results;
    }

    /**
     * 查询指定会话在历史存储中已落盘的最大可见 seq（受群成员可见版本区间约束）；无匹配消息返回 {@code 0}。
     */
    default long findMaxPersistedSeq(String conversationId, List<MemberVersionRange> visibleVersionRanges) {
        return 0L;
    }

    /**
     * 批量查询多个会话已落盘的最大可见 seq。
     */
    default Map<String, Long> findMaxPersistedSeqBatch(List<SeqRangeRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> results = new LinkedHashMap<>(requests.size());
        for (SeqRangeRequest request : requests) {
            if (request == null || request.getConversationId() == null || request.getConversationId().isBlank()) {
                continue;
            }
            long maxSeq = findMaxPersistedSeq(request.getConversationId(), request.getVisibleVersionRanges());
            if (maxSeq > 0L) {
                results.put(request.getConversationId(), maxSeq);
            }
        }
        return results;
    }

    MessageMutation findMutationById(String mutationId);

    MessageMutation upsertMutation(MessageMutation mutation);

    List<MessageMutation> findMutationsAfter(
            String conversationId,
            Instant afterCreatedAt,
            String afterMutationId,
            int limit);
}
