package com.cheeseocean.im.common.core.history;

/**
 * 历史消息或幂等映射写入时的确定性身份冲突异常。
 *
 * <p>仅在底层存储确认同一 {@code (conversationId, seq)} 或 {@code (conversationId, senderId, clientMsgId)}
 * 已绑定不同 {@code serverMsgId}/{@code seq} 时抛出；数据库连接失败、超时或死锁不得包装为此异常，
 * 以便上游微批监听器精准隔离冲突事件而不将瞬态基础设施故障误判为坏消息。</p>
 *
 * @author xxxcrel
 */
public class HistoryIdentityConflictException extends RuntimeException {

    public HistoryIdentityConflictException(String message) {
        super(message);
    }

    public HistoryIdentityConflictException(String message, Throwable cause) {
        super(message, cause);
    }
}
