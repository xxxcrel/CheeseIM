package com.cheeseocean.im.common.core.history;

/**
 * 历史消息或幂等映射写入时的确定性身份冲突异常。
 *
 * <p>仅在底层存储确认同一 {@code (conversationId, seq)} 或 {@code (conversationId, senderId, clientMsgId)}
 * 已绑定不同 {@code serverMsgId}、{@code seq} 或规范载荷指纹时抛出；
 * 数据库连接失败、超时或死锁不得包装为此异常，以便上游批监听器精准隔离冲突消息
 * 而非将瞬态基础设施故障误判为坏消息。</p>
 *
 * @author xxxcrel
 */
public class HistoryIdentityConflictException extends RuntimeException {

    /** 批内首个触发身份冲突的原始输入下标；无批上下文时为 {@code -1}。 */
    private final int originalIndex;

    public HistoryIdentityConflictException(String message) {
        this(-1, message);
    }

    public HistoryIdentityConflictException(String message, Throwable cause) {
        this(-1, message, cause);
    }

    public HistoryIdentityConflictException(int originalIndex, String message) {
        super(message);
        this.originalIndex = originalIndex;
    }

    public HistoryIdentityConflictException(int originalIndex, String message, Throwable cause) {
        super(message, cause);
        this.originalIndex = originalIndex;
    }

    /**
     * 返回批内首个冲突输入项的原始下标；非批量上下文返回 {@code -1}。
     */
    public int getOriginalIndex() {
        return originalIndex;
    }
}
