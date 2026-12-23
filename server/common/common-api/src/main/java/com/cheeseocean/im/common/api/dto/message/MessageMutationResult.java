package com.cheeseocean.im.common.api.dto.message;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import lombok.Data;

import java.io.Serializable;

/**
 * 单条消息撤回结果。
 *
 * @author xxxcrel
 */
@Data
public class MessageMutationResult implements Serializable {

    private static final long serialVersionUID = 1L;

    private boolean success;
    /** 拒绝时返回稳定非零 {@link ErrorCode} 数字码；成功为 0。 */
    private int errorCode;
    private String mutationId;
    private String conversationId;
    private String serverMsgId;
    private String operatorUserId;
    private String operatorName;
    private String targetSenderId;
    private String targetSenderName;
    private long revokedAt;
    private long mutationVersion;
    private String reason;

    /**
     * 创建撤回成功结果。
     */
    public static MessageMutationResult succeeded(
            String mutationId,
            String conversationId,
            String serverMsgId,
            String operatorUserId,
            String operatorName,
            String targetSenderId,
            String targetSenderName,
            long revokedAt,
            long mutationVersion,
            String reason) {
        MessageMutationResult result = new MessageMutationResult();
        result.setSuccess(true);
        result.setErrorCode(ErrorCode.SUCCESS.getCode());
        result.setMutationId(mutationId);
        result.setConversationId(conversationId);
        result.setServerMsgId(serverMsgId);
        result.setOperatorUserId(operatorUserId);
        result.setOperatorName(operatorName);
        result.setTargetSenderId(targetSenderId);
        result.setTargetSenderName(targetSenderName);
        result.setRevokedAt(revokedAt);
        result.setMutationVersion(mutationVersion);
        result.setReason(reason);
        return result;
    }

    /**
     * 创建类型化失败结果，仅接受非零 {@link ErrorCode}。
     */
    public static MessageMutationResult rejected(ErrorCode errorCode) {
        if (errorCode == null || errorCode.getCode() == 0) {
            throw new IllegalArgumentException("MessageMutationResult rejection requires a non-zero ErrorCode");
        }
        MessageMutationResult result = new MessageMutationResult();
        result.setSuccess(false);
        result.setErrorCode(errorCode.getCode());
        return result;
    }
}
