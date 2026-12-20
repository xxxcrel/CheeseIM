package com.cheeseocean.im.common.api.dto.conversation;

import lombok.Data;

import java.io.Serializable;

/**
 * 消息驱动的单聊/通知会话视图保障请求项。
 *
 * <p>携带触发消息批次的最高有效序号 {@code triggerSeq}，供 {@code postbook} 在补建缺失视图时区分
 * 首次建会话/删后新消息与历史旧消息重放，防止旧重放复活用户已删除或已清空的会话。</p>
 *
 * @author xxxcrel
 */
@Data
public class EnsureSingleConversationRequest implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 消息发送者用户 ID。 */
    private String senderId;
    /** 消息接收者用户 ID。 */
    private String receiverId;
    /** 规范会话 ID（如 {@code s:{min}:{max}}）。 */
    private String conversationId;
    /** 会话类型编码（对应 {@link com.cheeseocean.im.common.api.enums.ChatType#getCode()}）。 */
    private int conversationType;
    /** 触发本次会话保障的最高有效消息序号（>0 时启用删后/清空旧重放边界校验）。 */
    private long triggerSeq;
}
