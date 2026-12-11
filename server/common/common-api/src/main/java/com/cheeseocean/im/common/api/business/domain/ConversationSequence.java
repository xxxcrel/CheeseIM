package com.cheeseocean.im.common.api.business.domain;

import lombok.Data;

import java.io.Serializable;

/**
 * 会话级全局序列边界领域对象。
 *
 * <p>仅表达某条会话当前可见的全局消息水位，不携带用户维度字段。</p>
 *
 * @author xxxcrel
 */
@Data
public class ConversationSequence implements Serializable {

    /**
     * 会话唯一标识
     */
    private String conversationId;
    /**
     * 当前会话已分配的最大消息序列号
     */
    private long maxSeq;
    /**
     * 当前会话仍可见的最小消息序列号
     */
    private long minSeq;
}
