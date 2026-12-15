package com.cheeseocean.im.common.core.queue;

/**
 * 批量消费场景下的单条失败索引异常。
 *
 * <p>继承 {@link IllegalStateException} 并实现 {@link NonRetryableQueueFailure}；队列适配器（如 Kafka）
 * 捕获后转换为批内精准索引失败异常（{@code BatchListenerFailedException}），避免单条毒消息或权限拒绝
 * 连坐整批健康记录进入 DLT。永久性异常（如非法载荷、权限拒绝）标记 {@code nonRetryable=true}，
 * 直达 {@code .DLT} 而不阻塞分区空转重试。</p>
 *
 * @author xxxcrel
 */
public class BatchMessageProcessingException extends IllegalStateException implements NonRetryableQueueFailure {

    private final int failedIndex;
    private final boolean nonRetryable;

    public BatchMessageProcessingException(int failedIndex, String message) {
        this(failedIndex, message, null, false);
    }

    public BatchMessageProcessingException(int failedIndex, String message, Throwable cause) {
        this(failedIndex, message, cause, isCauseNonRetryable(cause));
    }

    private BatchMessageProcessingException(
            int failedIndex,
            String message,
            Throwable cause,
            boolean nonRetryable) {
        super(message, cause);
        this.failedIndex = Math.max(0, failedIndex);
        this.nonRetryable = nonRetryable;
    }

    public static BatchMessageProcessingException nonRetryable(int failedIndex, String message) {
        return new BatchMessageProcessingException(failedIndex, message, null, true);
    }

    public static BatchMessageProcessingException nonRetryable(int failedIndex, String message, Throwable cause) {
        return new BatchMessageProcessingException(failedIndex, message, cause, true);
    }

    public int getFailedIndex() {
        return failedIndex;
    }

    @Override
    public boolean isNonRetryable() {
        return nonRetryable;
    }

    private static boolean isCauseNonRetryable(Throwable cause) {
        Throwable cursor = cause;
        while (cursor != null) {
            if (cursor instanceof NonRetryableQueueFailure failure && failure.isNonRetryable()) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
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
