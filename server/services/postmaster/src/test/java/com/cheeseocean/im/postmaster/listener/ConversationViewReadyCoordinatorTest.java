package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dto.conversation.EnsureSingleConversationRequest;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link ConversationViewReadyCoordinator} 单元测试：覆盖单/群探针占位、{@code DEL:*} 保护、
 * 探针失败阻塞 CAS 写回及热命中跳过 RPC。
 */
class ConversationViewReadyCoordinatorTest {

    @Test
    void shouldSkipRpcWhenAllSingleConversationsAreAlreadyReady() {
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ConversationService conversationService = mock(ConversationService.class);
        when(stateStore.getConversationViewReadyTokens(Set.of("s:u1:u2", "g:crew")))
                .thenReturn(Map.of("s:u1:u2", ConversationStateStore.VIEW_READY_VALUE));

        ConversationViewReadyCoordinator coordinator = new ConversationViewReadyCoordinator(stateStore);
        Map<String, EnsureSingleConversationRequest> privateByConv = Map.of(
                "s:u1:u2", singleReq("s:u1:u2", "u1", "u2", 5L));

        Map<String, String> tokens = coordinator.ensureSingleConversationsAndLoadTokens(
                Set.of("s:u1:u2", "g:crew"), privateByConv, conversationService);

        assertEquals(ConversationStateStore.VIEW_READY_VALUE, tokens.get("s:u1:u2"));
        verifyNoInteractions(conversationService);
        verify(stateStore, never()).markConversationViewsReadyIfUnchanged(anyList());
    }

    @Test
    void shouldClaimProbeForColdSingleChatAndGuardDeletePendingBeforeCasWrite() {
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ConversationService conversationService = mock(ConversationService.class);
        when(stateStore.getConversationViewReadyTokens(Set.of("s:u1:u2", "s:u1:u3")))
                .thenReturn(Map.of("s:u1:u3", "DEL:pending-1"));
        when(stateStore.claimConversationViewProbeTokensIfAbsent(List.of("s:u1:u2")))
                .thenReturn(Map.of("s:u1:u2", "P:probe-1"));
        when(conversationService.ensureSingleChatConversations(anyList()))
                .thenReturn(Set.of("s:u1:u2", "s:u1:u3"));

        ConversationViewReadyCoordinator coordinator = new ConversationViewReadyCoordinator(stateStore);
        Map<String, EnsureSingleConversationRequest> privateByConv = new LinkedHashMap<>();
        privateByConv.put("s:u1:u2", singleReq("s:u1:u2", "u1", "u2", 1L));
        privateByConv.put("s:u1:u3", singleReq("s:u1:u3", "u1", "u3", 2L));

        coordinator.ensureSingleConversationsAndLoadTokens(
                Set.of("s:u1:u2", "s:u1:u3"), privateByConv, conversationService);

        verify(stateStore).markConversationViewsReadyIfUnchanged(List.of(
                new ConversationStateStore.ViewReadyCasUpdate(
                        "s:u1:u2", "P:probe-1", ConversationStateStore.VIEW_READY_VALUE)));
    }

    @Test
    void shouldSkipCasWriteForColdSingleChatWhenProbeClaimFailsAndRequireConversationService() {
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        when(stateStore.getConversationViewReadyTokens(Set.of("s:u1:u2")))
                .thenReturn(Map.of());
        when(stateStore.claimConversationViewProbeTokensIfAbsent(List.of("s:u1:u2")))
                .thenThrow(new IllegalStateException("redis down"));

        ConversationViewReadyCoordinator coordinator = new ConversationViewReadyCoordinator(stateStore);
        Map<String, EnsureSingleConversationRequest> privateByConv = Map.of(
                "s:u1:u2", singleReq("s:u1:u2", "u1", "u2", 1L));

        assertThrows(IllegalStateException.class, () ->
                coordinator.ensureSingleConversationsAndLoadTokens(
                        Set.of("s:u1:u2"), privateByConv, null));

        ConversationService conversationService = mock(ConversationService.class);
        when(conversationService.ensureSingleChatConversations(anyList()))
                .thenReturn(Set.of("s:u1:u2"));
        coordinator.ensureSingleConversationsAndLoadTokens(
                Set.of("s:u1:u2"), privateByConv, conversationService);

        verify(stateStore, never()).markConversationViewsReadyIfUnchanged(anyList());
    }

    @Test
    void shouldReturnTypedProbeClaimResultAndSkipMarkOnFailureOrDeletePending() {
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        when(stateStore.getConversationViewReadyToken("g:cold")).thenReturn(null);
        when(stateStore.claimConversationViewProbeTokenIfAbsent("g:cold")).thenReturn("P:g-1");
        when(stateStore.getConversationViewReadyToken("g:err"))
                .thenThrow(new RuntimeException("redis timeout"));

        ConversationViewReadyCoordinator coordinator = new ConversationViewReadyCoordinator(stateStore);

        ConversationViewReadyCoordinator.ProbeClaimResult coldClaim =
                coordinator.resolveGroupExpectedReadyToken("g:cold");
        assertFalse(coldClaim.claimFailed());
        assertEquals("P:g-1", coldClaim.expectedToken());

        ConversationViewReadyCoordinator.ProbeClaimResult failedClaim =
                coordinator.resolveGroupExpectedReadyToken("g:err");
        assertTrue(failedClaim.claimFailed());
        assertNull(failedClaim.expectedToken());

        coordinator.markGroupViewReadySafely("g:err", failedClaim, "R:1");
        coordinator.markGroupViewReadySafely(
                "g:del", new ConversationViewReadyCoordinator.ProbeClaimResult("DEL:1", false), "R:1");
        verify(stateStore, never()).markConversationViewReadyIfUnchanged(anyString(), anyString(), anyString());

        coordinator.markGroupViewReadySafely("g:cold", coldClaim, "R:2");
        verify(stateStore).markConversationViewReadyIfUnchanged("g:cold", "P:g-1", "R:2");
        assertTrue(coordinator.isGroupViewReady("R:2", 2L));
        assertFalse(coordinator.isGroupViewReady("R:1", 2L));
        assertFalse(coordinator.isGroupViewReady("R:1", 0L));
    }

    private static EnsureSingleConversationRequest singleReq(
            String convId, String senderId, String receiverId, long seq) {
        EnsureSingleConversationRequest req = new EnsureSingleConversationRequest();
        req.setConversationId(convId);
        req.setSenderId(senderId);
        req.setReceiverId(receiverId);
        req.setConversationType(1);
        req.setTriggerSeq(seq);
        return req;
    }
}
