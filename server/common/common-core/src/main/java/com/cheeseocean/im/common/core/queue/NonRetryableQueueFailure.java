package com.cheeseocean.im.common.core.queue;

/**
 * 标记队列消费异常为终态不可重试失败，由底层队列适配器跳过退避重试并直接转入死信主题。
 */
public interface NonRetryableQueueFailure {

    boolean isNonRetryable();
}
