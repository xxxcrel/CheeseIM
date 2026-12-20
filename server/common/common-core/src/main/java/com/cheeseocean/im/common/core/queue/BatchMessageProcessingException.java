package com.cheeseocean.im.common.core.queue;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * 批量消费场景下的单条失败索引异常。
 *
 * <p>{@code failedIndex} 必须为非负整数，且严格指向交给当前业务监听器的业务批次下标；
 * 仅当 {@code [0, failedIndex)} 内全部业务记录已有明确处理依据（已完成、已确认幂等重复或按规则忽略）时才允许上报。
 * 永久性确定失败（如非法载荷、权限拒绝、指纹冲突）标记 {@code nonRetryable=true}，
 * 由队列适配器在 DLT 发布得到确认后隔离该记录；禁止负索引归零，亦禁止从外层包装异常的 cause 链解出旧索引。</p>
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
        if (failedIndex < 0) {
            throw new IllegalArgumentException("Batch failedIndex must be non-negative: " + failedIndex);
        }
        this.failedIndex = failedIndex;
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
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        while (cursor != null && visited.add(cursor)) {
            if (cursor instanceof NonRetryableQueueFailure failure && failure.isNonRetryable()) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    /**
     * 仅返回直接抛出的 {@link BatchMessageProcessingException}，不从外层包装异常的 cause 链解出旧索引。
     */
    public static BatchMessageProcessingException unwrap(Throwable throwable) {
        return throwable instanceof BatchMessageProcessingException batchException ? batchException : null;
    }
}
