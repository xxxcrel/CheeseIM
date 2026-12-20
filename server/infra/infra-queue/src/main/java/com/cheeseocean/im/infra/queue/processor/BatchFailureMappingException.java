package com.cheeseocean.im.infra.queue.processor;

/**
 * 批量消费失败位置不确定或索引越界异常。
 *
 * <p>不继承 {@code BatchMessageProcessingException} 且不实现 {@code NonRetryableQueueFailure}，
 * 用于阻断非法下标、分组交错未完成前序或原生 {@code BatchListenerFailedException} 绕过映射，
 * 确保不会产生可提交的单条失败。</p>
 */
public final class BatchFailureMappingException extends IllegalStateException {

    public BatchFailureMappingException(String message) {
        super(message);
    }
}
