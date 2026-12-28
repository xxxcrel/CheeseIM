package com.cheeseocean.im.common.core.history;

import com.cheeseocean.im.common.api.dto.conversation.MemberVersionRange;
import com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest;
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

    /**
     * 在历史存储本地事务内原子提交一批候选消息的 seq 分配、消息槽位、附件元数据与幂等映射。
     *
     * <p>契约约束：
     * <ul>
     *   <li>若底层使用单一物理历史库，整个批次必须在同一数据库事务内原子完成；若跨多个物理库分片，
     *       须按原输入顺序切分为可独立提交的段分别原子提交，失败段之后不得越序提交。</li>
     *   <li>返回结果严格按 {@link HistoryCommitInput#originalIndex()} 对齐输入顺序；批内出现相同规范身份
     *       （{@code conversationId + senderId + clientMsgId}）且 {@code payloadFingerprint} 一致时，
     *       至多分号并落库一次。</li>
     *   <li>若批内或库内已有映射与当前 {@code payloadFingerprint} 冲突，或 {@code (conversationId, seq)} /
     *       映射身份绑定了不一致的 {@code serverMsgId} 或 {@code seq}，必须回滚整笔事务并抛出携带
     *       <strong>首个冲突 {@code originalIndex}</strong> 的 {@link HistoryIdentityConflictException}。</li>
     *   <li>命中既有已提交映射时：若原消息已撤回则返回 {@link HistoryCommitStatus#REPLAYED_REVOKED}；
     *       若历史正文已按明确保留期规则可证明过期则返回 {@link HistoryCommitStatus#REPLAYED_EXPIRED}；
     *       若映射存在但槽位缺失且无法证明过期，或映射与槽位不一致，必须抛出 {@link HistoryIntegrityException}，
     *       严禁重新分配 seq 或猜测过期。</li>
     *   <li>{@link HistoryCommitInput#replayOnly()} 为真时只能恢复已存在映射；映射缺失按原始下标确定性拒绝，
     *       不得分配序号或写入历史、附件、映射及相关状态。首次写入群消息必须携带正数候选群版本；版本缺失按可重试系统故障处理。</li>
     *   <li>数据库连接失败、超时、死锁重试耗尽等技术故障必须抛出技术性运行时异常，不得包装为
     *       {@link HistoryIdentityConflictException}。</li>
     * </ul></p>
     *
     * @param inputs 按原始输入顺序排列的待提交候选消息列表
     * @return 与输入一一对应且按原序排列的提交结果列表
     */
    List<HistoryCommitResult> commitBatch(List<HistoryCommitInput> inputs);

    /**
     * 从历史域序列表读取会话当前已提交最大 seq；不存在记录时返回 {@code 0}。
     *
     * <p>必须直接读取历史域序列表，不得回退扫描历史消息表最大行，
     * 避免历史清理导致已提交上界回退。</p>
     */
    long findCommittedMaxSeq(String conversationId);

    /**
     * 批量从历史域序列表读取多个会话的已提交最大 seq，缺失或为 {@code 0} 的会话不出现在返回 Map 中。
     *
     * <p>必须直接批量读取历史域序列表。</p>
     */
    Map<String, Long> findCommittedMaxSeqBatch(Collection<String> conversationIds);

    /**
     * 从历史域序列表读取会话全局清理下界 {@code minSeq}；不存在记录时返回 {@code 0}。
     *
     * <p>必须直接读取历史域序列表。</p>
     */
    long findMinSeq(String conversationId);

    /**
     * 在历史域序列表更新会话全局可见下界 {@code minSeq}。
     *
     * <p>必须直接写入历史域序列表。</p>
     */
    void setMinSeq(String conversationId, long minSeq);

    /**
     * 读取会话最近最多 {@code limit} 条消息槽位，按 {@code seq} 降序返回。
     */
    default List<MessageSlot> findRecentMessages(String conversationId, int limit) {
        return findRecentMessages(conversationId, limit, 0L, null);
    }

    /**
     * 在清空下界（{@code seq > minSeq}）与群成员可见版本区间约束下读取最近最多 {@code limit} 条消息槽位。
     *
     * <p>实现须在执行 {@code limit} 前应用下界与版本区间过滤；{@code visibleVersionRanges == null} 表示不限版本，
     * 空列表须 fail-closed 返回空列表。</p>
     */
    List<MessageSlot> findRecentMessages(
            String conversationId,
            int limit,
            long minSeq,
            List<MemberVersionRange> visibleVersionRanges);

    /**
     * 按 {@code [beginSeq, endSeq]} 区间执行有界升序分页扫描，最多返回 {@code limit} 条消息槽位。
     */
    default MessageRangeSlice findMessagesBySeqRange(
            String conversationId,
            long beginSeq,
            long endSeq,
            int limit) {
        return findMessagesBySeqRange(conversationId, beginSeq, endSeq, limit, null);
    }

    /**
     * 按 {@code [beginSeq, endSeq]} 与群成员可见版本区间执行有界升序分页扫描。
     *
     * <p>实现须在执行 {@code limit} 前应用版本区间过滤；{@code visibleVersionRanges == null} 时不限制成员版本，
     * 空列表须 fail-closed 返回空切片。</p>
     */
    MessageRangeSlice findMessagesBySeqRange(
            String conversationId,
            long beginSeq,
            long endSeq,
            int limit,
            List<MemberVersionRange> visibleVersionRanges);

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
     * 按 {@code (conversationId, senderId, clientMsgId)} 查询消息映射；不得跨发送者复用。
     */
    MessageIdMapping findMappingByClientMessageId(
            String conversationId,
            String senderId,
            String clientMsgId);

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
    Map<String, MessageIdMapping> findMappingsByServerMessageIds(Collection<String> serverMsgIds);

    /**
     * 批量检查指定会话中已落盘历史消息的 seq 集合。
     */
    Set<Long> findExistingSeqs(String conversationId, Collection<Long> seqs);

    /**
     * 统计 {@code (afterSeq, upToSeq]} 内对 {@code readerUserId} 有效的未读收件消息数
     *（排除自身发送、明确不计未读与已撤回消息，且不计 seq 空洞）。
     */
    default long countUnreadMessages(String conversationId, String readerUserId, long afterSeq, long upToSeq) {
        return countUnreadMessages(conversationId, readerUserId, afterSeq, upToSeq, null);
    }

    /**
     * 在给定群成员可见版本区间内统计 {@code (afterSeq, upToSeq]} 真实未读收件消息数。
     *
     * <p>{@code visibleVersionRanges == null} 表示不限版本；空列表须 fail-closed 返回 {@code 0}；
     * 非空版本区间不得回退为全量计数。</p>
     */
    long countUnreadMessages(
            String conversationId,
            String readerUserId,
            long afterSeq,
            long upToSeq,
            List<MemberVersionRange> visibleVersionRanges);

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
    long findMaxPersistedSeq(String conversationId, List<MemberVersionRange> visibleVersionRanges);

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
