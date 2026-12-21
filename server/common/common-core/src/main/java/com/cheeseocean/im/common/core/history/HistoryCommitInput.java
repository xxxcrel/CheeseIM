package com.cheeseocean.im.common.core.history;

import com.cheeseocean.im.common.api.dto.message.Message;

/**
 * 历史原子提交单条输入项，保留入站下标、规范身份、载荷指纹、候选群版本与仅重放约束。
 *
 * @author xxxcrel
 */
public record HistoryCommitInput(
        int originalIndex,
        String conversationId,
        String payloadFingerprint,
        Message message,
        long candidateMembershipVersion,
        boolean replayOnly) {

    /**
     * 校验提交输入的基本不变量。
     */
    public HistoryCommitInput {
        if (originalIndex < 0) {
            throw new IllegalArgumentException("originalIndex must be non-negative");
        }
        if (conversationId == null || conversationId.isBlank()) {
            throw new IllegalArgumentException("conversationId must not be blank");
        }
        if (payloadFingerprint == null || payloadFingerprint.isBlank()) {
            throw new IllegalArgumentException("payloadFingerprint must not be blank");
        }
        if (message == null) {
            throw new IllegalArgumentException("message must not be null");
        }
        if (message.getSenderId() == null || message.getSenderId().isBlank()) {
            throw new IllegalArgumentException("message.senderId must not be blank");
        }
        if (message.getClientMsgId() == null || message.getClientMsgId().isBlank()) {
            throw new IllegalArgumentException("message.clientMsgId must not be blank");
        }
        if (candidateMembershipVersion < 0L) {
            throw new IllegalArgumentException("candidateMembershipVersion must be non-negative");
        }
    }

    /**
     * 构造对应的规范业务消息唯一身份三元组。
     */
    public MessageHistoryRepository.ClientMessageIdentity identity() {
        return new MessageHistoryRepository.ClientMessageIdentity(
                conversationId,
                message.getSenderId(),
                message.getClientMsgId());
    }
}
