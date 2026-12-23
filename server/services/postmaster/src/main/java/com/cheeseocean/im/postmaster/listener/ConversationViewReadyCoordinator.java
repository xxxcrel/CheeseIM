package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dto.conversation.EnsureSingleConversationRequest;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 会话视图就绪令牌协作者，统一维护单聊与普通群 {@code conv:view_ready} 的探针占位、
 * {@code DEL:*} 并发删除保护与 CAS 就绪写回语义。
 *
 * @author xxxcrel
 */
@Component
@RequiredArgsConstructor
class ConversationViewReadyCoordinator {

    private static final Logger log = CommonLoggers.POSTMASTER;

    private final ConversationStateStore conversationStateStore;

    /**
     * 视图就绪探针占位结果；以显式 {@code claimFailed} 标识替代魔法字符串哨兵。
     */
    record ProbeClaimResult(
            String expectedToken,
            boolean claimFailed) {
    }

    /**
     * 批量读取会话视图就绪令牌，并对未就绪的 {@code PRIVATE} 会话通过探针占位与单次批量 RPC
     * 幂等补建参与者视图后执行 CAS 写回；返回的令牌快照供上游判断普通群是否需建会话。
     */
    Map<String, String> ensureSingleConversationsAndLoadTokens(
            Set<String> checkConvIds,
            Map<String, EnsureSingleConversationRequest> privateByConv,
            ConversationService conversationService) {
        if (checkConvIds == null || checkConvIds.isEmpty()) {
            return Map.of();
        }
        Map<String, String> viewReadyTokens = conversationStateStore == null
                ? Map.of()
                : safeTokens(conversationStateStore.getConversationViewReadyTokens(checkConvIds));
        if (privateByConv == null || privateByConv.isEmpty()) {
            return viewReadyTokens;
        }
        List<EnsureSingleConversationRequest> unconfirmed = new ArrayList<>(privateByConv.size());
        List<String> coldMissingIds = new ArrayList<>();
        Map<String, String> expectedTokens = new LinkedHashMap<>(privateByConv.size());
        for (EnsureSingleConversationRequest req : privateByConv.values()) {
            String convId = req.getConversationId();
            String token = viewReadyTokens.get(convId);
            if (!ConversationStateStore.VIEW_READY_VALUE.equals(token)) {
                unconfirmed.add(req);
                if (token == null) {
                    coldMissingIds.add(convId);
                } else {
                    expectedTokens.put(convId, token);
                }
            }
        }
        if (unconfirmed.isEmpty()) {
            return viewReadyTokens;
        }
        Set<String> probeFailedIds = claimSingleViewProbeTokens(coldMissingIds, expectedTokens);
        if (conversationService == null) {
            throw new IllegalStateException("ConversationService is unavailable for ingress conversation creation");
        }
        Set<String> confirmed = conversationService.ensureSingleChatConversations(unconfirmed);
        markSingleViewsReadySafely(confirmed, privateByConv.keySet(), expectedTokens, probeFailedIds);
        return viewReadyTokens;
    }

    /**
     * 为普通群解析或占位 {@code conv:view_ready} 期望令牌；探针占位异常时返回失败标志以阻断后续 CAS。
     */
    ProbeClaimResult resolveGroupExpectedReadyToken(String conversationId) {
        if (conversationStateStore == null || isBlank(conversationId)) {
            return new ProbeClaimResult(null, false);
        }
        try {
            String token = conversationStateStore.getConversationViewReadyToken(conversationId);
            if (token != null) {
                return new ProbeClaimResult(token, false);
            }
            return new ProbeClaimResult(
                    conversationStateStore.claimConversationViewProbeTokenIfAbsent(conversationId), false);
        } catch (RuntimeException ex) {
            log.warn("event=group_view_probe_claim_failed conversationId={}",
                    conversationId, SafeLogSanitizer.sanitizeThrowable(ex));
            return new ProbeClaimResult(null, true);
        }
    }

    /**
     * 在探针占位有效且非删除进行态（{@code DEL:*}）时，安全执行普通群视图就绪 CAS 写回。
     */
    void markGroupViewReadySafely(
            String conversationId,
            ProbeClaimResult probeClaim,
            String readyValue) {
        if (conversationStateStore == null || isBlank(conversationId) || isBlank(readyValue)) {
            return;
        }
        if (probeClaim == null || probeClaim.claimFailed() || isDeletePendingToken(probeClaim.expectedToken())) {
            return;
        }
        try {
            conversationStateStore.markConversationViewReadyIfUnchanged(
                    conversationId, probeClaim.expectedToken(), readyValue);
        } catch (RuntimeException ex) {
            log.warn("event=group_view_ready_cache_write_failed conversationId={} readyValue={}",
                    conversationId, readyValue, SafeLogSanitizer.sanitizeThrowable(ex));
        }
    }

    /**
     * 判断缓存的普通群视图令牌是否已满足指定成员版本。
     */
    boolean isGroupViewReady(String cachedToken, long membershipVersion) {
        return membershipVersion > 0L
                && ConversationStateStore.groupViewReadyValue(membershipVersion).equals(cachedToken);
    }

    private Set<String> claimSingleViewProbeTokens(
            List<String> coldMissingIds,
            Map<String, String> expectedTokens) {
        if (coldMissingIds.isEmpty() || conversationStateStore == null) {
            return Set.of();
        }
        try {
            // 冷未命中在调用 postbook 前原子占位非空探针 P:<uuid>，消除删除失效令牌淘汰后的 null->R ABA 风险。
            Map<String, String> claimed = safeTokens(
                    conversationStateStore.claimConversationViewProbeTokensIfAbsent(coldMissingIds));
            expectedTokens.putAll(claimed);
            return Set.of();
        } catch (RuntimeException ex) {
            log.warn("event=single_view_probe_claim_failed conversationCount={}",
                    coldMissingIds.size(), SafeLogSanitizer.sanitizeThrowable(ex));
            return new LinkedHashSet<>(coldMissingIds);
        }
    }

    private void markSingleViewsReadySafely(
            Set<String> confirmed,
            Set<String> singleConvIds,
            Map<String, String> expectedTokens,
            Set<String> probeFailedIds) {
        if (confirmed == null || confirmed.isEmpty() || conversationStateStore == null) {
            return;
        }
        List<ConversationStateStore.ViewReadyCasUpdate> casUpdates = new ArrayList<>(confirmed.size());
        for (String convId : confirmed) {
            if (!singleConvIds.contains(convId) || probeFailedIds.contains(convId)) {
                continue;
            }
            String expected = expectedTokens.get(convId);
            // 观测到删除进行中令牌 DEL:* 时严禁尝试回写就绪态。
            if (isDeletePendingToken(expected)) {
                continue;
            }
            casUpdates.add(new ConversationStateStore.ViewReadyCasUpdate(
                    convId, expected, ConversationStateStore.VIEW_READY_VALUE));
        }
        if (casUpdates.isEmpty()) {
            return;
        }
        try {
            conversationStateStore.markConversationViewsReadyIfUnchanged(casUpdates);
        } catch (RuntimeException ex) {
            log.warn("event=conversation_view_ready_cache_write_failed conversationCount={}",
                    casUpdates.size(), SafeLogSanitizer.sanitizeThrowable(ex));
        }
    }

    private static boolean isDeletePendingToken(String token) {
        return token != null && token.startsWith(ConversationStateStore.VIEW_DELETE_PENDING_PREFIX);
    }

    private static Map<String, String> safeTokens(Map<String, String> tokens) {
        return tokens == null ? Map.of() : tokens;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
