package com.cheeseocean.im.postbox.listener;

import com.cheeseocean.im.common.api.enums.PushOutcomeType;

/**
 * 离线推送消费异常，用于向 QueueAdapter 明确信号重试或收敛到 DLT。
 *
 * @author xxxcrel
 */
public class OfflinePushDeliveryException extends RuntimeException {

    private final PushOutcomeType outcome;

    public OfflinePushDeliveryException(PushOutcomeType outcome, String message) {
        super(message);
        this.outcome = outcome == null ? PushOutcomeType.RETRYABLE_FAILED : outcome;
    }

    public PushOutcomeType getOutcome() {
        return outcome;
    }
}
