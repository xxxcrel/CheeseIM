package com.cheeseocean.im.common.core.history;

import com.cheeseocean.im.common.core.history.model.MessageSlot;

/**
 * 历史原子提交单条结果，承载最终已提交身份、seq、首次群版本与原槽位快照。
 *
 * @author xxxcrel
 */
public record HistoryCommitResult(
        int originalIndex,
        String conversationId,
        String senderId,
        String clientMsgId,
        String serverMsgId,
        long seq,
        long sendTime,
        long membershipVersion,
        String payloadFingerprint,
        HistoryCommitStatus status,
        MessageSlot snapshot) {

    /**
     * 校验提交结果的必要不变量。
     */
    public HistoryCommitResult {
        if (status == null) {
            throw new IllegalArgumentException("status must not be null");
        }
        if (originalIndex < 0) {
            throw new IllegalArgumentException("originalIndex must be non-negative");
        }
        if (seq <= 0L) {
            throw new IllegalArgumentException("seq must be positive");
        }
        if (conversationId == null || conversationId.isBlank()) {
            throw new IllegalArgumentException("conversationId must not be blank");
        }
        if (senderId == null || senderId.isBlank()) {
            throw new IllegalArgumentException("senderId must not be blank");
        }
        if (clientMsgId == null || clientMsgId.isBlank()) {
            throw new IllegalArgumentException("clientMsgId must not be blank");
        }
        if (serverMsgId == null || serverMsgId.isBlank()) {
            throw new IllegalArgumentException("serverMsgId must not be blank");
        }
    }

    /**
     * 是否为本次事务首次分号并提交。
     */
    public boolean isNewlyCommitted() {
        return status == HistoryCommitStatus.NEWLY_COMMITTED;
    }

    /**
     * 是否命中既有已提交映射（含正常快照、已撤回与已过期）。
     */
    public boolean isReplayed() {
        return status == HistoryCommitStatus.REPLAYED_EXISTING
                || status == HistoryCommitStatus.REPLAYED_REVOKED
                || status == HistoryCommitStatus.REPLAYED_EXPIRED;
    }

    /**
     * 命中的既有消息是否已撤回。
     */
    public boolean isRevoked() {
        return status == HistoryCommitStatus.REPLAYED_REVOKED;
    }

    /**
     * 命中的既有消息正文是否已按保留期规则过期。
     */
    public boolean isExpired() {
        return status == HistoryCommitStatus.REPLAYED_EXPIRED;
    }
}
