package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.send.MessageSendFingerprint;
import com.cheeseocean.im.common.core.store.idempotency.ingress.IngressMessageInboxStore;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * {@code INGRESS} 收件箱租约协作者，负责批量认领、活跃租约等待、冲突前缀释放、
 * 异常兜底释放与投递 ACK 后的批量完成。
 *
 * @author xxxcrel
 */
@Component
@RequiredArgsConstructor
class IngressInboxCoordinator {

    private static final long MAX_INBOX_LEASE_WAIT_MS = 5_000L;

    private final IngressMessageInboxStore ingressMessageInboxStore;

    record ClaimCandidate(
            String inboxKey,
            String payloadFingerprint,
            int firstOriginalIndex) {
    }

    record ConflictFailure(
            int originalIndex,
            String reason) {
    }

    record ClaimBatchResult(
            List<ClaimCandidate> acquiredCandidates,
            ConflictFailure conflictFailure) {
    }

    /**
     * 计算消息对应的收件箱幂等键。
     */
    String inboxKey(Message message) {
        return RedisKeys.ingressMessageInbox(
                MessageSendFingerprint.serverMessageIdHash(message.getServerMsgId()));
    }

    /**
     * 批量 claim 收件箱租约。出现 {@code CONFLICT} 时记录首个冲突的原始位置、释放冲突项及之后的已获租约，
     * 并在确认冲突前序无活跃 {@code IN_PROGRESS} 租约后返回待执行前缀；任意存储/契约异常按系统失败上抛。
     */
    ClaimBatchResult claimBatch(List<ClaimCandidate> initialCandidates, String ownerToken) {
        if (initialCandidates == null || initialCandidates.isEmpty()) {
            return new ClaimBatchResult(List.of(), null);
        }
        List<ClaimCandidate> activeCandidates = initialCandidates;
        ConflictFailure conflictFailure = null;
        long deadlineMillis = System.currentTimeMillis() + MAX_INBOX_LEASE_WAIT_MS;
        List<String> keysToReleaseOnError = List.of();
        try {
            while (!activeCandidates.isEmpty()) {
                int activeSize = activeCandidates.size();
                List<IngressMessageInboxStore.ClaimRequest> requests = new ArrayList<>(activeSize);
                List<String> requestedKeys = new ArrayList<>(activeSize);
                for (ClaimCandidate candidate : activeCandidates) {
                    requests.add(new IngressMessageInboxStore.ClaimRequest(
                            candidate.inboxKey(),
                            candidate.payloadFingerprint()));
                    requestedKeys.add(candidate.inboxKey());
                }
                keysToReleaseOnError = requestedKeys;
                long now = System.currentTimeMillis();
                List<IngressMessageInboxStore.Claim> claims =
                        ingressMessageInboxStore.claimBatch(requests, ownerToken, now);
                validateClaims(claims, requestedKeys);

                int conflictPos = findFirstConflictIndex(claims);
                int prefixLimit = conflictPos >= 0 ? conflictPos : claims.size();
                if (conflictPos >= 0 && conflictFailure == null) {
                    conflictFailure = new ConflictFailure(
                            activeCandidates.get(conflictPos).firstOriginalIndex(),
                            "Stable serverMsgId carries conflicting ingress payload");
                }
                long earliestLease = findEarliestInProgressLease(claims, prefixLimit);
                if (earliestLease == Long.MAX_VALUE) {
                    List<ClaimCandidate> acquiredPrefix = new ArrayList<>(prefixLimit);
                    List<String> prefixAcquiredKeys = new ArrayList<>(prefixLimit);
                    for (int i = 0; i < prefixLimit; i++) {
                        if (claims.get(i).status() == IngressMessageInboxStore.ClaimStatus.ACQUIRED) {
                            ClaimCandidate candidate = activeCandidates.get(i);
                            acquiredPrefix.add(candidate);
                            prefixAcquiredKeys.add(candidate.inboxKey());
                        }
                    }
                    List<String> trailingAcquiredKeys = collectAcquiredKeys(claims, prefixLimit, claims.size());
                    // 若释放尾项失败，仅对尚未释放的前序已获租约兜底释放，避免重复释放尾项或自抑制异常。
                    keysToReleaseOnError = prefixAcquiredKeys;
                    if (!trailingAcquiredKeys.isEmpty()) {
                        ingressMessageInboxStore.releaseBatch(trailingAcquiredKeys, ownerToken);
                    }
                    return new ClaimBatchResult(acquiredPrefix, conflictFailure);
                }

                List<String> acquiredKeys = collectAcquiredKeys(claims, 0, claims.size());
                keysToReleaseOnError = List.of();
                if (!acquiredKeys.isEmpty()) {
                    ingressMessageInboxStore.releaseBatch(acquiredKeys, ownerToken);
                }
                long remainingBudget = deadlineMillis - System.currentTimeMillis();
                if (remainingBudget <= 0L) {
                    throw new IllegalStateException("Timed out waiting for ingress inbox lease");
                }
                if (conflictPos >= 0) {
                    activeCandidates = new ArrayList<>(activeCandidates.subList(0, conflictPos));
                }
                waitForLease(Math.min(Math.max(1L, earliestLease - now), remainingBudget));
            }
            return new ClaimBatchResult(List.of(), conflictFailure);
        } catch (RuntimeException exception) {
            // claimBatch 可能部分取得租约后才失败；release 仅作用于当前 owner。
            releaseKeysQuietly(keysToReleaseOnError, ownerToken, exception);
            throw exception;
        }
    }

    /**
     * 下游投递与扩散任务均取得发布 ACK 后批量标记收件箱完成，并同步清理待释放在途键集合。
     */
    void completeKeys(List<String> completedKeys, String ownerToken, Set<String> pendingKeys) {
        if (completedKeys == null || completedKeys.isEmpty()) {
            return;
        }
        ingressMessageInboxStore.completeBatch(completedKeys, ownerToken);
        if (pendingKeys != null) {
            for (String completedKey : completedKeys) {
                pendingKeys.remove(completedKey);
            }
        }
    }

    /**
     * 释放指定收件箱键集合（仅释放仍在 {@code pendingKeys} 中的在途租约）。
     */
    void releaseKeys(Collection<String> keys, String ownerToken, Set<String> pendingKeys) {
        if (keys == null || keys.isEmpty()) {
            return;
        }
        List<String> keysToRelease = new ArrayList<>(keys.size());
        for (String key : keys) {
            if (key != null && (pendingKeys == null || pendingKeys.remove(key))) {
                keysToRelease.add(key);
            }
        }
        if (!keysToRelease.isEmpty()) {
            ingressMessageInboxStore.releaseBatch(keysToRelease, ownerToken);
        }
    }

    /**
     * 异常处理兜底释放当前 owner 仍持有的在途租约，将释放异常以 suppressed 附加至原异常而不掩盖根因。
     */
    void releaseKeysQuietly(
            Collection<String> keys,
            String ownerToken,
            RuntimeException primaryException) {
        if (keys == null || keys.isEmpty()) {
            return;
        }
        try {
            ingressMessageInboxStore.releaseBatch(new ArrayList<>(keys), ownerToken);
        } catch (RuntimeException releaseFailure) {
            if (releaseFailure != primaryException) {
                primaryException.addSuppressed(releaseFailure);
            }
        }
    }

    private static void validateClaims(
            List<IngressMessageInboxStore.Claim> claims,
            List<String> requestedKeys) {
        if (claims == null || claims.size() != requestedKeys.size()) {
            throw new IllegalStateException("Ingress inbox returned incomplete claim batch");
        }
        for (int i = 0; i < claims.size(); i++) {
            IngressMessageInboxStore.Claim claim = claims.get(i);
            if (claim == null || claim.status() == null || !requestedKeys.get(i).equals(claim.key())) {
                throw new IllegalStateException("Ingress inbox returned mismatched claim identity");
            }
        }
    }

    private static int findFirstConflictIndex(List<IngressMessageInboxStore.Claim> claims) {
        for (int i = 0; i < claims.size(); i++) {
            if (claims.get(i).status() == IngressMessageInboxStore.ClaimStatus.CONFLICT) {
                return i;
            }
        }
        return -1;
    }

    private static long findEarliestInProgressLease(
            List<IngressMessageInboxStore.Claim> claims,
            int prefixLimit) {
        long earliestLease = Long.MAX_VALUE;
        for (int i = 0; i < prefixLimit; i++) {
            IngressMessageInboxStore.Claim claim = claims.get(i);
            if (claim.status() == IngressMessageInboxStore.ClaimStatus.IN_PROGRESS) {
                earliestLease = Math.min(earliestLease, claim.leaseUntil());
            }
        }
        return earliestLease;
    }

    private static List<String> collectAcquiredKeys(
            List<IngressMessageInboxStore.Claim> claims,
            int fromIndex,
            int toIndex) {
        List<String> acquiredKeys = new ArrayList<>();
        for (int i = fromIndex; i < toIndex; i++) {
            if (claims.get(i).status() == IngressMessageInboxStore.ClaimStatus.ACQUIRED) {
                acquiredKeys.add(claims.get(i).key());
            }
        }
        return acquiredKeys;
    }

    private static void waitForLease(long remainingMillis) {
        try {
            Thread.sleep(Math.max(1L, Math.min(1_000L, remainingMillis)));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for ingress inbox lease", exception);
        }
    }
}
