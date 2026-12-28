package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.dto.conversation.MemberVersionRange;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.core.history.HistoryCommitInput;
import com.cheeseocean.im.common.core.history.HistoryCommitResult;
import com.cheeseocean.im.common.core.history.HistoryCommitStatus;
import com.cheeseocean.im.common.core.history.HistoryIdentityConflictException;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.AttachmentMetadata;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageMutation;
import com.cheeseocean.im.common.core.history.model.MessageSlot;

import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 入站测试共用的内存历史仓储基类。
 *
 * <p>仅提供测试显式需要的序列上界查询与快照/冲突辅助；所有未覆写的端口方法均抛出
 * {@link UnsupportedOperationException}，避免被误调用时静默返回零值或空结果。</p>
 */
abstract class AbstractInMemoryMessageHistoryRepository implements MessageHistoryRepository {

    protected final Map<ClientMessageIdentity, HistoryCommitResult> byIdentity = new ConcurrentHashMap<>();
    protected final Map<String, AtomicLong> maxSeqByConv = new ConcurrentHashMap<>();

    protected void validateNoFingerprintConflict(List<HistoryCommitInput> inputs) {
        for (HistoryCommitInput input : inputs) {
            HistoryCommitResult existing = byIdentity.get(input.identity());
            if (existing != null && !Objects.equals(existing.payloadFingerprint(), input.payloadFingerprint())) {
                throw new HistoryIdentityConflictException(
                        input.originalIndex(), "Conflicting payloadFingerprint");
            }
        }
    }

    protected HistoryCommitResult replayCommitResult(
            HistoryCommitInput input,
            HistoryCommitResult existing,
            HistoryCommitStatus status) {
        return new HistoryCommitResult(
                input.originalIndex(),
                existing.conversationId(),
                existing.senderId(),
                existing.clientMsgId(),
                existing.serverMsgId(),
                existing.seq(),
                existing.sendTime(),
                existing.membershipVersion(),
                existing.payloadFingerprint(),
                status,
                existing.snapshot());
    }

    protected long nextSeq(String conversationId) {
        return maxSeqByConv.computeIfAbsent(conversationId, ignored -> new AtomicLong(0L)).incrementAndGet();
    }

    protected long committedMaxSeq(String conversationId) {
        AtomicLong max = maxSeqByConv.get(conversationId);
        return max == null ? 0L : max.get();
    }

    protected static MessageSlot toSnapshotSlot(Message msg, long seq, long membershipVersion) {
        MessageSlot slot = new MessageSlot();
        slot.setSeq(seq);
        slot.setClientMsgId(msg.getClientMsgId());
        slot.setServerMsgId(msg.getServerMsgId());
        slot.setSenderId(msg.getSenderId());
        slot.setReceiverId(msg.getReceiverId());
        slot.setGroupId(msg.getGroupId());
        slot.setSessionType(msg.getChatType() == null ? null : msg.getChatType().getCode());
        slot.setContentType(msg.getContentType() == null ? null : msg.getContentType().getCode());
        slot.setContent(msg.getContent());
        slot.setSendTime(msg.getSendTime() == null ? 0L : msg.getSendTime());
        slot.setCreateTime(msg.getCreateTime());
        slot.setMembershipVersion(membershipVersion);
        slot.setOptions(msg.getOptions());
        return slot;
    }

    @Override
    public long findCommittedMaxSeq(String conversationId) {
        return committedMaxSeq(conversationId);
    }

    @Override
    public Map<String, Long> findCommittedMaxSeqBatch(Collection<String> conversationIds) {
        if (conversationIds == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> result = new LinkedHashMap<>();
        for (String conversationId : conversationIds) {
            long maxSeq = committedMaxSeq(conversationId);
            if (maxSeq > 0L) {
                result.put(conversationId, maxSeq);
            }
        }
        return result;
    }

    @Override
    public long findMinSeq(String conversationId) {
        throw unsupported("findMinSeq");
    }

    @Override
    public void setMinSeq(String conversationId, long minSeq) {
        throw unsupported("setMinSeq");
    }

    @Override
    public List<MessageSlot> findRecentMessages(
            String conversationId,
            int limit,
            long minSeq,
            List<MemberVersionRange> visibleVersionRanges) {
        throw unsupported("findRecentMessages");
    }

    @Override
    public MessageRangeSlice findMessagesBySeqRange(
            String conversationId,
            long beginSeq,
            long endSeq,
            int limit,
            List<MemberVersionRange> visibleVersionRanges) {
        throw unsupported("findMessagesBySeqRange");
    }

    @Override
    public MessageSlot findSlot(String conversationId, long seq) {
        throw unsupported("findSlot");
    }

    @Override
    public AttachmentMetadata findAttachmentMetadata(String attachmentId) {
        throw unsupported("findAttachmentMetadata");
    }

    @Override
    public List<MessageMutation> findRevokedMutations(List<String> serverMsgIds) {
        throw unsupported("findRevokedMutations");
    }

    @Override
    public MessageIdMapping findMappingByServerMessageId(String serverMsgId) {
        throw unsupported("findMappingByServerMessageId");
    }

    @Override
    public MessageIdMapping findMappingByClientMessageId(
            String conversationId,
            String senderId,
            String clientMsgId) {
        if (conversationId == null || senderId == null || clientMsgId == null) {
            return null;
        }
        HistoryCommitResult existing = byIdentity.get(
                new ClientMessageIdentity(conversationId, senderId, clientMsgId));
        if (existing == null) {
            return null;
        }
        MessageIdMapping mapping = new MessageIdMapping();
        mapping.setId(conversationId + ":" + senderId + ":" + clientMsgId);
        mapping.setConversationId(existing.conversationId());
        mapping.setSenderId(existing.senderId());
        mapping.setClientMsgId(existing.clientMsgId());
        mapping.setServerMsgId(existing.serverMsgId());
        mapping.setSeq(existing.seq());
        mapping.setSendTime(existing.sendTime());
        mapping.setPayloadFingerprint(existing.payloadFingerprint());
        return mapping;
    }

    @Override
    public Map<String, MessageIdMapping> findMappingsByServerMessageIds(Collection<String> serverMsgIds) {
        throw unsupported("findMappingsByServerMessageIds");
    }

    @Override
    public Set<Long> findExistingSeqs(String conversationId, Collection<Long> seqs) {
        throw unsupported("findExistingSeqs");
    }

    @Override
    public long countUnreadMessages(
            String conversationId,
            String readerUserId,
            long afterSeq,
            long upToSeq,
            List<MemberVersionRange> visibleVersionRanges) {
        throw unsupported("countUnreadMessages");
    }

    @Override
    public long findMaxPersistedSeq(String conversationId, List<MemberVersionRange> visibleVersionRanges) {
        throw unsupported("findMaxPersistedSeq");
    }

    @Override
    public MessageMutation findMutationById(String mutationId) {
        throw unsupported("findMutationById");
    }

    @Override
    public MessageMutation upsertMutation(MessageMutation mutation) {
        throw unsupported("upsertMutation");
    }

    @Override
    public List<MessageMutation> findMutationsAfter(
            String conversationId,
            Instant afterCreatedAt,
            String afterMutationId,
            int limit) {
        throw unsupported("findMutationsAfter");
    }

    private UnsupportedOperationException unsupported(String methodName) {
        return new UnsupportedOperationException(
                getClass().getSimpleName() + " does not support " + methodName);
    }
}
