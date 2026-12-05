package com.cheeseocean.im.common.api.dto.push;

import com.cheeseocean.im.common.api.enums.PushOutcomeType;

import java.io.Serializable;

/**
 * 离线推送调用结果。
 */
public class PushResult implements Serializable {

    private static final long serialVersionUID = 1L;

    private boolean         success;
    private String          userId;
    private String          provider;
    private String          traceId;
    private PushOutcomeType outcome;

    public static PushResult success(String userId, String provider) {
        PushResult result = new PushResult();
        result.success = true;
        result.userId = userId;
        result.provider = provider;
        result.outcome = PushOutcomeType.SUCCEEDED;
        return result;
    }

    public static PushResult failed(String userId, String traceId) {
        return terminalFailed(userId, traceId);
    }

    public static PushResult suppressed(String userId, String reason) {
        PushResult result = new PushResult();
        result.success = false;
        result.userId = userId;
        result.traceId = reason;
        result.outcome = PushOutcomeType.SUPPRESSED;
        return result;
    }

    public static PushResult retryableFailed(String userId, String reason) {
        PushResult result = new PushResult();
        result.success = false;
        result.userId = userId;
        result.traceId = reason;
        result.outcome = PushOutcomeType.RETRYABLE_FAILED;
        return result;
    }

    public static PushResult ambiguous(String userId, String reason) {
        PushResult result = new PushResult();
        result.success = false;
        result.userId = userId;
        result.traceId = reason;
        result.outcome = PushOutcomeType.AMBIGUOUS;
        return result;
    }

    public static PushResult terminalFailed(String userId, String reason) {
        PushResult result = new PushResult();
        result.success = false;
        result.userId = userId;
        result.traceId = reason;
        result.outcome = PushOutcomeType.TERMINAL_FAILED;
        return result;
    }

    public boolean isSuccess() {
        return success;
    }

    public String getUserId() {
        return userId;
    }

    public String getProvider() {
        return provider;
    }

    public String getTraceId() {
        return traceId;
    }

    public PushOutcomeType getOutcome() {
        if (outcome != null) {
            return outcome;
        }
        return success ? PushOutcomeType.SUCCEEDED : PushOutcomeType.TERMINAL_FAILED;
    }

    public boolean isSuppressed() {
        return getOutcome() == PushOutcomeType.SUPPRESSED;
    }

    public boolean isRetryable() {
        return getOutcome() == PushOutcomeType.RETRYABLE_FAILED;
    }

    public boolean isAmbiguous() {
        return getOutcome() == PushOutcomeType.AMBIGUOUS;
    }

    public boolean isTerminalFailure() {
        return getOutcome() == PushOutcomeType.TERMINAL_FAILED;
    }
}
