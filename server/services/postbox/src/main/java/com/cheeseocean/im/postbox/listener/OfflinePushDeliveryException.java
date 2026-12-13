package com.cheeseocean.im.postbox.listener;

import com.cheeseocean.im.common.api.enums.PushOutcomeType;
import com.cheeseocean.im.common.core.queue.NonRetryableQueueFailure;

/**
 * 离线推送消费异常，用于向 QueueAdapter 明确信号重试或收敛到 DLT。
 *
 * @author xxxcrel
 */
public class OfflinePushDeliveryException extends RuntimeException implements NonRetryableQueueFailure {

    private final PushOutcomeType outcome;

    public OfflinePushDeliveryException(PushOutcomeType outcome, String message) {
        super(message);
        this.outcome = outcome == null ? PushOutcomeType.RETRYABLE_FAILED : outcome;
    }

    public PushOutcomeType getOutcome() {
        return outcome;
    }

    @Override
    public boolean isNonRetryable() {
        return outcome == PushOutcomeType.TERMINAL_FAILED;
    }
}
