package com.cheeseocean.im.postbox.service;

import com.cheeseocean.im.common.api.enums.DeliveryState;
import com.cheeseocean.im.postbox.state.PushStateStore;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * @author xxxcrel
 */
class PostmanDecisionServiceTest {

    @Test
    void shouldNotPushWhenAnotherDeviceAlreadyConfirmedReceipt() {
        PushDecisionService service = new PushDecisionService();
        PushDecisionService.PushDecision decision = service.decide(
                new PushStateStore.PushClaim(null, DeliveryState.ONLINE_CONFIRMED, false));

        assertFalse(decision.shouldPush());
    }

    @Test
    void sameServerMsgIdShouldNotCreateDuplicatePushAttempt() {
        PushDecisionService service = new PushDecisionService();
        PushDecisionService.PushDecision decision = service.decide(
                new PushStateStore.PushClaim(null, DeliveryState.INBOXED, true));

        assertFalse(decision.shouldPush());
    }
}
