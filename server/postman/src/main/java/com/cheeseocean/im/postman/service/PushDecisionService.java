package com.cheeseocean.im.postman.service;

import com.cheeseocean.im.common.api.enums.DeliveryState;
import com.cheeseocean.im.common.api.enums.PushOutcomeType;
import com.cheeseocean.im.postman.entity.PushAttempt;
import com.cheeseocean.im.postman.state.PushStateStore;
import org.springframework.stereotype.Service;

/**
 * 离线推送执行资格决策器。
 *
 * <p>将 {@link PushStateStore.PushClaim} 映射为是否执行厂商推送以及被拒时的结果分类（抑制 / 重试 / 模糊 / 终态）。</p>
 */
@Service
public class PushDecisionService {

    public PushDecision decide(PushStateStore.PushClaim claim) {
        if (claim == null) {
            return new PushDecision(false, null, "claim-missing", PushOutcomeType.RETRYABLE_FAILED);
        }
        if (claim.deliveryState() == DeliveryState.ONLINE_CONFIRMED || claim.deliveryState() == DeliveryState.READ) {
            return new PushDecision(false, null, "already-confirmed", PushOutcomeType.SUPPRESSED);
        }
        PushStateStore.ClaimStatus status = claim.status();
        if (claim.claimed()) {
            return new PushDecision(true, claim.claimedAttempt(), "created", PushOutcomeType.SUCCEEDED);
        }
        if (status == null) {
            return claim.duplicateAttempt()
                    ? new PushDecision(false, null, "duplicate-attempt", PushOutcomeType.SUPPRESSED)
                    : new PushDecision(false, null, "claim-rejected", PushOutcomeType.RETRYABLE_FAILED);
        }
        return switch (status) {
            case CLAIMED -> new PushDecision(true, claim.claimedAttempt(), "created", PushOutcomeType.SUCCEEDED);
            case ALREADY_CONFIRMED -> new PushDecision(false, null, "already-confirmed", PushOutcomeType.SUPPRESSED);
            case ALREADY_SUCCEEDED -> new PushDecision(false, null, "already-succeeded", PushOutcomeType.SUPPRESSED);
            case SKIPPED -> new PushDecision(false, null, "skipped", PushOutcomeType.SUPPRESSED);
            case CANCELLED -> new PushDecision(false, null, "cancelled", PushOutcomeType.SUPPRESSED);
            case LEGACY_CLAIMED -> new PushDecision(false, null, "duplicate-attempt", PushOutcomeType.SUPPRESSED);
            case IN_FLIGHT -> new PushDecision(false, null, "attempt-in-flight", PushOutcomeType.RETRYABLE_FAILED);
            case AMBIGUOUS_ACTIVE -> new PushDecision(false, null, "ambiguous-in-flight", PushOutcomeType.AMBIGUOUS);
            case TERMINAL_FAILED -> new PushDecision(false, null, "terminal-failed", PushOutcomeType.TERMINAL_FAILED);
            case EXHAUSTED -> new PushDecision(false, null, "max-attempts-exhausted", PushOutcomeType.TERMINAL_FAILED);
        };
    }

    public record PushDecision(boolean shouldPush,
                               PushAttempt attempt,
                               String reason,
                               PushOutcomeType rejectionOutcome) {
        public PushDecision(boolean shouldPush, PushAttempt attempt, String reason) {
            this(shouldPush, attempt, reason,
                    shouldPush ? PushOutcomeType.SUCCEEDED : PushOutcomeType.SUPPRESSED);
        }
    }
}
