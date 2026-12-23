package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.core.store.idempotency.ingress.IngressMessageInboxStore;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link IngressInboxCoordinator} 单元测试：覆盖批量 claim、冲突前缀保留与尾项释放、
 * 活跃租约等待重入、完成清理及异常兜底释放（含 suppressed 保护）。
 */
class IngressInboxCoordinatorTest {

    @Test
    void shouldReturnAcquiredPrefixAndReleaseTrailingKeysOnConflict() {
        IngressMessageInboxStore store = mock(IngressMessageInboxStore.class);
        IngressInboxCoordinator coordinator = new IngressInboxCoordinator(store);

        List<IngressInboxCoordinator.ClaimCandidate> candidates = List.of(
                new IngressInboxCoordinator.ClaimCandidate("k1", "fp1", 0),
                new IngressInboxCoordinator.ClaimCandidate("k2", "fp2", 2),
                new IngressInboxCoordinator.ClaimCandidate("k3", "fp3", 4));
        when(store.claimBatch(anyList(), eq("owner-1"), anyLong())).thenReturn(List.of(
                new IngressMessageInboxStore.Claim("k1", IngressMessageInboxStore.ClaimStatus.ACQUIRED, 1_000L),
                new IngressMessageInboxStore.Claim("k2", IngressMessageInboxStore.ClaimStatus.CONFLICT, 0L),
                new IngressMessageInboxStore.Claim("k3", IngressMessageInboxStore.ClaimStatus.ACQUIRED, 1_000L)));

        IngressInboxCoordinator.ClaimBatchResult result = coordinator.claimBatch(candidates, "owner-1");

        assertEquals(1, result.acquiredCandidates().size());
        assertEquals("k1", result.acquiredCandidates().get(0).inboxKey());
        assertNotNull(result.conflictFailure());
        assertEquals(2, result.conflictFailure().originalIndex());
        verify(store).releaseBatch(List.of("k3"), "owner-1");
    }

    @Test
    void shouldReleaseAcquiredAndRetryWhenEarlierEntryIsInProgress() {
        IngressMessageInboxStore store = mock(IngressMessageInboxStore.class);
        IngressInboxCoordinator coordinator = new IngressInboxCoordinator(store);

        List<IngressInboxCoordinator.ClaimCandidate> candidates = List.of(
                new IngressInboxCoordinator.ClaimCandidate("k1", "fp1", 0),
                new IngressInboxCoordinator.ClaimCandidate("k2", "fp2", 1));
        when(store.claimBatch(anyList(), eq("owner-2"), anyLong()))
                .thenAnswer(inv -> {
                    long now = inv.getArgument(2);
                    return List.of(
                            new IngressMessageInboxStore.Claim(
                                    "k1", IngressMessageInboxStore.ClaimStatus.IN_PROGRESS, now + 5L),
                            new IngressMessageInboxStore.Claim(
                                    "k2", IngressMessageInboxStore.ClaimStatus.ACQUIRED, now + 5_000L));
                })
                .thenReturn(List.of(
                        new IngressMessageInboxStore.Claim(
                                "k1", IngressMessageInboxStore.ClaimStatus.COMPLETED, 0L),
                        new IngressMessageInboxStore.Claim(
                                "k2", IngressMessageInboxStore.ClaimStatus.ACQUIRED, 5_000L)));

        IngressInboxCoordinator.ClaimBatchResult result = coordinator.claimBatch(candidates, "owner-2");

        verify(store).releaseBatch(List.of("k2"), "owner-2");
        assertEquals(1, result.acquiredCandidates().size());
        assertEquals("k2", result.acquiredCandidates().get(0).inboxKey());
    }

    @Test
    void shouldReleaseOnlyPrefixWhenTrailingReleaseFailsAndAvoidSelfSuppression() {
        IngressMessageInboxStore store = mock(IngressMessageInboxStore.class);
        IngressInboxCoordinator coordinator = new IngressInboxCoordinator(store);

        List<IngressInboxCoordinator.ClaimCandidate> candidates = List.of(
                new IngressInboxCoordinator.ClaimCandidate("k1", "fp1", 0),
                new IngressInboxCoordinator.ClaimCandidate("k2", "fp2", 1),
                new IngressInboxCoordinator.ClaimCandidate("k3", "fp3", 2));
        when(store.claimBatch(anyList(), eq("owner-3"), anyLong())).thenReturn(List.of(
                new IngressMessageInboxStore.Claim("k1", IngressMessageInboxStore.ClaimStatus.ACQUIRED, 1_000L),
                new IngressMessageInboxStore.Claim("k2", IngressMessageInboxStore.ClaimStatus.CONFLICT, 0L),
                new IngressMessageInboxStore.Claim("k3", IngressMessageInboxStore.ClaimStatus.ACQUIRED, 1_000L)));

        RuntimeException trailingFailure = new IllegalStateException("trailing release failed");
        RuntimeException prefixCleanupFailure = new IllegalStateException("prefix cleanup failed");
        doThrow(trailingFailure).when(store).releaseBatch(List.of("k3"), "owner-3");
        doThrow(prefixCleanupFailure).when(store).releaseBatch(List.of("k1"), "owner-3");

        RuntimeException thrown = assertThrows(IllegalStateException.class,
                () -> coordinator.claimBatch(candidates, "owner-3"));

        assertSame(trailingFailure, thrown);
        assertEquals(1, thrown.getSuppressed().length);
        assertSame(prefixCleanupFailure, thrown.getSuppressed()[0]);
        verify(store, never()).releaseBatch(eq(List.of("k1", "k2", "k3")), anyString());
    }

    @Test
    void shouldCompleteAndReleasePendingKeysSafely() {
        IngressMessageInboxStore store = mock(IngressMessageInboxStore.class);
        IngressInboxCoordinator coordinator = new IngressInboxCoordinator(store);

        Set<String> pending = new LinkedHashSet<>(List.of("k1", "k2", "k3"));
        coordinator.completeKeys(List.of("k1"), "owner", pending);
        verify(store).completeBatch(List.of("k1"), "owner");
        assertEquals(Set.of("k2", "k3"), pending);

        coordinator.releaseKeys(List.of("k1", "k2"), "owner", pending);
        verify(store).releaseBatch(List.of("k2"), "owner");
        assertEquals(Set.of("k3"), pending);

        RuntimeException primary = new IllegalStateException("boom");
        doThrow(primary).when(store).releaseBatch(anyList(), anyString());
        coordinator.releaseKeysQuietly(pending, "owner", primary);
        assertTrue(primary.getSuppressed().length == 0);
    }
}
