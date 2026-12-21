package com.cheeseocean.im.common.core.history;

/**
 * 历史存储数据完整性异常。
 *
 * <p>当已持久化 {@code MessageIdMapping} 与 {@code MessageSlot} 不一致时抛出，例如映射存在但槽位缺失
 * 且无法按保留期规则证明已过期，或映射中的 {@code serverMsgId}/{@code seq} 与槽位记录不一致。
 * 该异常用于阻止错误重新分号，并将存储数据异常与身份冲突及瞬态基础设施故障区分开。</p>
 *
 * @author xxxcrel
 */
public class HistoryIntegrityException extends RuntimeException {

    /** 触发异常的原始批输入下标；无批上下文时为 {@code -1}。 */
    private final int originalIndex;
    /** 关联会话标识，可为 {@code null}。 */
    private final String conversationId;
    /** 关联客户端消息标识，可为 {@code null}。 */
    private final String clientMsgId;

    public HistoryIntegrityException(String message) {
        this(-1, null, null, message);
    }

    public HistoryIntegrityException(String message, Throwable cause) {
        this(-1, null, null, message, cause);
    }

    public HistoryIntegrityException(int originalIndex, String message) {
        this(originalIndex, null, null, message);
    }

    public HistoryIntegrityException(
            int originalIndex,
            String conversationId,
            String clientMsgId,
            String message) {
        super(message);
        this.originalIndex = originalIndex;
        this.conversationId = conversationId;
        this.clientMsgId = clientMsgId;
    }

    public HistoryIntegrityException(
            int originalIndex,
            String conversationId,
            String clientMsgId,
            String message,
            Throwable cause) {
        super(message, cause);
        this.originalIndex = originalIndex;
        this.conversationId = conversationId;
        this.clientMsgId = clientMsgId;
    }

    /**
     * 返回触发异常的原始批输入下标；非批量上下文返回 {@code -1}。
     */
    public int getOriginalIndex() {
        return originalIndex;
    }

    /**
     * 返回关联会话标识，可能为 {@code null}。
     */
    public String getConversationId() {
        return conversationId;
    }

    /**
     * 返回关联客户端消息标识，可能为 {@code null}。
     */
    public String getClientMsgId() {
        return clientMsgId;
    }
}
