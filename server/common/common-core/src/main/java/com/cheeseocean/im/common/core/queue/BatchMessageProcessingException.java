package com.cheeseocean.im.common.core.queue;

/**
 * 批量消费场景下的单条失败索引异常。
 *
 * <p>继承 {@link IllegalStateException} 以兼容既有异常契约；队列适配器（如 Kafka）捕获后
 * 可转换为批内精准索引失败异常（{@code BatchListenerFailedException}），避免单条毒消息或权限竞态
 * 连坐整批健康记录进入 DLT。</p>
 *
 * @author xxxcrel
 */
public class BatchMessageProcessingException extends IllegalStateException {

    private final int failedIndex;

    public BatchMessageProcessingException(int failedIndex, String message) {
        super(message);
        this.failedIndex = Math.max(0, failedIndex);
    }

    public BatchMessageProcessingException(int failedIndex, String message, Throwable cause) {
        super(message, cause);
        this.failedIndex = Math.max(0, failedIndex);
    }

    public int getFailedIndex() {
        return failedIndex;
    }

    /**
     * 从异常因果链中提取首个 {@link BatchMessageProcessingException}，未命中返回 null。
     */
    public static BatchMessageProcessingException unwrap(Throwable throwable) {
        Throwable cursor = throwable;
        while (cursor != null) {
            if (cursor instanceof BatchMessageProcessingException batchException) {
                return batchException;
            }
            cursor = cursor.getCause();
        }
        return null;
    }
}
