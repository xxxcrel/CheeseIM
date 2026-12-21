package com.cheeseocean.im.common.core.send;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.dto.message.SendMessageReq;
import com.cheeseocean.im.common.api.dto.message.SendMessageResp;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.GroupSendPermissionCode;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionDecision;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionRequest;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionResult;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionService;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionRequest;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionResult;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionService;
import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import com.cheeseocean.im.common.core.ops.OpsEmergencyGuard;
import com.cheeseocean.im.common.core.store.idempotency.message.MessageSendInboxStore;
import com.cheeseocean.im.common.core.util.ConversationIdUtil;
import com.cheeseocean.im.common.core.util.IdGenerator;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * 无状态消息发送核心编排管线，供 {@code postoffice} 本地直调与 {@code postmaster} 导出
 * {@code MessageSender} RPC（承接 S2S 代发与系统通知）。
 *
 * <p>核心不变量：仅依赖 common-core port，不耦合任何 Mongo/Redis/Kafka 具体实现；
 * 严格执行 send-inbox 幂等、远期持久映射恢复、权限聚合校验、broker ACK 后标记 accepted。</p>
 *
 * @author xxxcrel
 */
public class MessageSendPipeline {

    private final IngressMessagePublisher ingressMessagePublisher;
    private final MessageSendInboxStore messageSendInboxStore;
    private final MessageHistoryRepository messageHistoryRepository;
    private final Supplier<MessageSendPermissionService> messageSendPermissionSupplier;
    private final Supplier<GroupMessageSendPermissionService> groupMessageSendPermissionSupplier;
    private final MessageContentFilter messageContentFilter;
    private final OpsEmergencyGuard emergencyGuard;

    public MessageSendPipeline(
            IngressMessagePublisher ingressMessagePublisher,
            MessageSendInboxStore messageSendInboxStore,
            MessageHistoryRepository messageHistoryRepository,
            Supplier<MessageSendPermissionService> messageSendPermissionSupplier,
            Supplier<GroupMessageSendPermissionService> groupMessageSendPermissionSupplier) {
        this(
                ingressMessagePublisher,
                messageSendInboxStore,
                messageHistoryRepository,
                messageSendPermissionSupplier,
                groupMessageSendPermissionSupplier,
                null,
                null);
    }

    public MessageSendPipeline(
            IngressMessagePublisher ingressMessagePublisher,
            MessageSendInboxStore messageSendInboxStore,
            MessageHistoryRepository messageHistoryRepository,
            Supplier<MessageSendPermissionService> messageSendPermissionSupplier,
            Supplier<GroupMessageSendPermissionService> groupMessageSendPermissionSupplier,
            MessageContentFilter messageContentFilter) {
        this(
                ingressMessagePublisher,
                messageSendInboxStore,
                messageHistoryRepository,
                messageSendPermissionSupplier,
                groupMessageSendPermissionSupplier,
                messageContentFilter,
                null);
    }

    public MessageSendPipeline(
            IngressMessagePublisher ingressMessagePublisher,
            MessageSendInboxStore messageSendInboxStore,
            MessageHistoryRepository messageHistoryRepository,
            Supplier<MessageSendPermissionService> messageSendPermissionSupplier,
            Supplier<GroupMessageSendPermissionService> groupMessageSendPermissionSupplier,
            MessageContentFilter messageContentFilter,
            OpsEmergencyGuard emergencyGuard) {
        this.ingressMessagePublisher = ingressMessagePublisher;
        this.messageSendInboxStore = messageSendInboxStore;
        this.messageHistoryRepository = messageHistoryRepository;
        this.messageSendPermissionSupplier = messageSendPermissionSupplier;
        this.groupMessageSendPermissionSupplier = groupMessageSendPermissionSupplier;
        this.messageContentFilter = messageContentFilter;
        this.emergencyGuard = emergencyGuard;
    }

    public SendMessageResp sendMessage(SendMessageReq req) {
        long startedAtNanos = ImMetrics.startTimer();
        String result = OpsConstants.RESULT_INTERNAL_ERROR;
        try {
            PreparedSend prepared = prepareSend(req);
            if (prepared.immediateResp() != null) {
                result = sendResult(prepared.immediateResp());
                return prepared.immediateResp();
            }
            try {
                ingressMessagePublisher.publish(prepared.message());
            } catch (RuntimeException exception) {
                result = failureResult(exception, OpsConstants.RESULT_QUEUE_FAILED);
                releaseAfterFailure(prepared.inboxKey(), prepared.ownerToken(), exception);
                throw exception;
            }
            SendMessageResp resp = markAcceptedAndBuildResp(prepared);
            result = sendResult(resp);
            return resp;
        } catch (RuntimeException exception) {
            result = failureResult(exception, result);
            throw exception;
        } finally {
            recordSendOutcome(result, startedAtNanos);
        }
    }

    /**
     * 异步发送消息：前置幂等抢占与权限校验仍在调用方线程顺序完成（保证同连接入队 FIFO），
     * 仅将入口队列写入与 broker ACK 后的 accepted 落盘解耦为非阻塞 Future。
     *
     * @param req                发送请求
     * @param completionExecutor broker ACK 后的回调执行器，避免阻塞 Kafka producer I/O 线程
     */
    public CompletableFuture<SendMessageResp> sendMessageAsync(SendMessageReq req, Executor completionExecutor) {
        return sendMessageAsync(req, null, completionExecutor);
    }

    /**
     * 全链路异步发送消息：当提供独立 {@code prepareExecutor} 时，将前置 Redis inbox 抢占与权限校验
     * 从网关分片线程卸载至独立有界执行池，避免下游 RPC 抖动引发同分片队头阻塞。
     */
    public CompletableFuture<SendMessageResp> sendMessageAsync(
            SendMessageReq req,
            Executor prepareExecutor,
            Executor completionExecutor) {
        long startedAtNanos = ImMetrics.startTimer();
        AtomicReference<String> failureResult = new AtomicReference<>(OpsConstants.RESULT_INTERNAL_ERROR);
        CompletableFuture<SendMessageResp> future;
        try {
            if (prepareExecutor != null) {
                future = CompletableFuture.supplyAsync(() -> prepareSend(req), prepareExecutor)
                        .thenCompose(prepared -> publishPreparedAsync(prepared, completionExecutor, failureResult));
            } else {
                future = publishPreparedAsync(prepareSend(req), completionExecutor, failureResult);
            }
        } catch (RuntimeException exception) {
            future = CompletableFuture.failedFuture(exception);
        }
        return future.whenComplete((resp, throwable) -> recordSendOutcome(
                throwable == null ? sendResult(resp) : failureResult(throwable, failureResult.get()),
                startedAtNanos));
    }

    private CompletableFuture<SendMessageResp> publishPreparedAsync(
            PreparedSend prepared,
            Executor completionExecutor,
            AtomicReference<String> failureResult) {
        if (prepared.immediateResp() != null) {
            return CompletableFuture.completedFuture(prepared.immediateResp());
        }

        CompletableFuture<Void> publishFuture;
        try {
            publishFuture = ingressMessagePublisher.publishAsync(prepared.message());
        } catch (RuntimeException exception) {
            failureResult.set(OpsConstants.RESULT_QUEUE_FAILED);
            releaseAfterFailure(prepared.inboxKey(), prepared.ownerToken(), exception);
            return CompletableFuture.failedFuture(exception);
        }
        if (publishFuture.isDone()) {
            return publishFuture.handle((ignored, throwable) -> finalizeAfterPublish(throwable, prepared, failureResult));
        }
        Executor executor = completionExecutor != null ? completionExecutor : Runnable::run;
        return publishFuture.handleAsync(
                (ignored, throwable) -> finalizeAfterPublish(throwable, prepared, failureResult), executor);
    }

    private PreparedSend prepareSend(SendMessageReq req) {
        Message msg = req == null ? null : req.getMsg();
        if (msg == null || msg.getContentType() == ContentType.TYPING) {
            // 输入中只能走 CHAT_TYPING 控制命令，禁止混入 ingress/history/seq 主链路。
            return PreparedSend.immediate(rejectedResp(msg == null ? new Message() : msg, ErrorCode.INVALID_PARAM));
        }
        if (msg.getClientMsgId() == null || msg.getClientMsgId().isBlank()
                || msg.getSenderId() == null || msg.getSenderId().isBlank()) {
            return PreparedSend.immediate(rejectedResp(msg, ErrorCode.INVALID_PARAM));
        }
        if (emergencyGuard != null) {
            if (emergencyGuard.isMaintenanceReadonly()) {
                return PreparedSend.immediate(rejectedResp(msg, ErrorCode.MSG_SEND_FAILED));
            }
            if (msg.getChatType() == ChatType.GROUP && !emergencyGuard.isGroupChatSendEnabled()) {
                return PreparedSend.immediate(rejectedResp(msg, ErrorCode.MSG_SEND_FAILED));
            }
        }
        if (msg.getGatewayRecvAtMs() <= 0L) {
            msg.setGatewayRecvAtMs(System.currentTimeMillis());
        }
        String conversationId = ConversationIdUtil.buildConversationId(
                msg.getChatType(), msg.getSenderId(), msg.getReceiverId(), msg.getGroupId());
        MessageOptions options = MessageOptionPolicy.fillDefaultOptions(msg);
        // 只归一化客户端静态选项；动态权限对 needOfflinePush 的改写不能改变重试身份。
        String payloadFingerprint = MessageSendFingerprint.payload(msg);
        String inboxKey = RedisKeys.messageSendInbox(MessageSendFingerprint.identity(
                msg.getSenderId(),
                conversationId,
                msg.getClientMsgId()));
        String ownerToken = IdGenerator.generateUUID();
        boolean defaultOfflinePush = Boolean.TRUE.equals(options.getNeedOfflinePush());
        boolean inlineOfflinePushSupported = messageSendInboxStore.supportsInlineOfflinePushClaim();
        MessageSendInboxStore.Claim claim = inlineOfflinePushSupported
                ? messageSendInboxStore.claim(
                        inboxKey,
                        payloadFingerprint,
                        IdGenerator.generateMsgId(),
                        ownerToken,
                        System.currentTimeMillis(),
                        defaultOfflinePush)
                : messageSendInboxStore.claim(
                        inboxKey,
                        payloadFingerprint,
                        IdGenerator.generateMsgId(),
                        ownerToken,
                        System.currentTimeMillis());

        if (claim.status() == MessageSendInboxStore.ClaimStatus.CONFLICT) {
            msg.setServerMsgId(null);
            return PreparedSend.immediate(rejectedResp(msg, ErrorCode.IDEMPOTENCY_CONFLICT));
        }

        msg.setServerMsgId(claim.serverMsgId());
        // 客户端时间不参与撤回窗口和历史排序真相；重试继续使用首次 claim 固定的服务端时间。
        msg.setSendTime(claim.createdAt());
        msg.setCreateTime(claim.createdAt());

        if (claim.status() == MessageSendInboxStore.ClaimStatus.ACCEPTED) {
            return PreparedSend.immediate(buildResp(msg, true, claim.acceptedAt(), ErrorCode.SUCCESS));
        }
        if (claim.status() == MessageSendInboxStore.ClaimStatus.IN_PROGRESS) {
            return PreparedSend.immediate(rejectedResp(msg, ErrorCode.MESSAGE_IN_PROGRESS));
        }

        // Redis send-inbox 过期后的远期重放：回查持久映射，复用既有 serverMsgId 并检测载荷冲突。
        SendMessageResp durableReplayResp = tryRecoverFromDurableMapping(
                msg, conversationId, inboxKey, payloadFingerprint, ownerToken);
        if (durableReplayResp != null) {
            return PreparedSend.immediate(durableReplayResp);
        }

        Boolean effectiveOfflinePush = claim.effectiveOfflinePush();
        // 首次允许结果会固定有效推送策略；租约恢复复用该结果，不让动态配置变化改写同一消息。
        if (effectiveOfflinePush == null) {
            try {
                if (messageContentFilter != null) {
                    MessageContentFilter.FilterDecision decision =
                            messageContentFilter.evaluate(msg, conversationId);
                    if (decision != null && decision.isBlocked()) {
                        messageSendInboxStore.release(inboxKey, ownerToken);
                        msg.setServerMsgId(null);
                        return PreparedSend.immediate(rejectedResp(msg, ErrorCode.MSG_CONTENT_BLOCKED));
                    }
                }
                SendMessageResp blocked = checkMessagePermission(msg, conversationId, options);
                if (blocked != null) {
                    messageSendInboxStore.release(inboxKey, ownerToken);
                    msg.setServerMsgId(null);
                    blocked.setServerMsgId(null);
                    return PreparedSend.immediate(blocked);
                }
            } catch (RuntimeException exception) {
                releaseAfterFailure(inboxKey, ownerToken, exception);
                throw exception;
            }
        }
        if (effectiveOfflinePush == null) {
            boolean resolvedOfflinePush = Boolean.TRUE.equals(options.getNeedOfflinePush());
            // 支持内联默认推送策略且权限决策未改写默认值时，免去第二次 Redis Lua 往返。
            if (inlineOfflinePushSupported && resolvedOfflinePush == defaultOfflinePush) {
                effectiveOfflinePush = resolvedOfflinePush;
            } else {
                try {
                    effectiveOfflinePush = messageSendInboxStore.bindEffectiveOfflinePush(
                            inboxKey,
                            ownerToken,
                            resolvedOfflinePush);
                } catch (RuntimeException exception) {
                    releaseAfterFailure(inboxKey, ownerToken, exception);
                    throw exception;
                }
            }
        }
        options.setNeedOfflinePush(effectiveOfflinePush);
        return PreparedSend.ready(msg, inboxKey, payloadFingerprint, claim.serverMsgId(), ownerToken);
    }

    private SendMessageResp finalizeAfterPublish(
            Throwable throwable, PreparedSend prepared, AtomicReference<String> failureResult) {
        if (throwable != null) {
            failureResult.set(OpsConstants.RESULT_QUEUE_FAILED);
            RuntimeException failure = unwrapRuntime(throwable);
            releaseAfterFailure(prepared.inboxKey(), prepared.ownerToken(), failure);
            throw failure;
        }
        return markAcceptedAndBuildResp(prepared);
    }

    private SendMessageResp markAcceptedAndBuildResp(PreparedSend prepared) {
        // 消息进入入口队列并取得 broker ACK 后才标记 accepted。
        MessageSendInboxStore.Acceptance acceptance = messageSendInboxStore.markAccepted(
                prepared.inboxKey(),
                prepared.payloadFingerprint(),
                prepared.serverMsgId(),
                System.currentTimeMillis());
        if (acceptance.firstAccepted()) {
            ImMetrics.chatSendFirstAccepted();
        }
        return buildResp(prepared.message(), true, acceptance.acceptedAt(), ErrorCode.SUCCESS);
    }

    private static RuntimeException unwrapRuntime(Throwable throwable) {
        Throwable current = throwable;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        if (current instanceof RuntimeException runtime) {
            return runtime;
        }
        return new IllegalStateException("Failed to publish ingress message", current);
    }

    private record PreparedSend(
            SendMessageResp immediateResp,
            Message message,
            String inboxKey,
            String payloadFingerprint,
            String serverMsgId,
            String ownerToken) {

        private static PreparedSend immediate(SendMessageResp resp) {
            return new PreparedSend(resp, null, null, null, null, null);
        }

        private static PreparedSend ready(
                Message message,
                String inboxKey,
                String payloadFingerprint,
                String serverMsgId,
                String ownerToken) {
            return new PreparedSend(null, message, inboxKey, payloadFingerprint, serverMsgId, ownerToken);
        }
    }

    private SendMessageResp tryRecoverFromDurableMapping(
            Message msg,
            String conversationId,
            String inboxKey,
            String payloadFingerprint,
            String ownerToken) {
        if (messageHistoryRepository == null) {
            return null;
        }
        MessageIdMapping existing = messageHistoryRepository.findMappingByClientMessageId(
                conversationId, msg.getSenderId(), msg.getClientMsgId());
        if (existing == null || existing.getServerMsgId() == null || existing.getServerMsgId().isBlank()) {
            return null;
        }
        if (existing.getSeq() != null && existing.getSeq() > 0L) {
            MessageSlot slot = messageHistoryRepository.findSlot(conversationId, existing.getSeq());
            if (slot != null && !matchesPersistedPayload(msg, slot)) {
                messageSendInboxStore.release(inboxKey, ownerToken);
                msg.setServerMsgId(null);
                return rejectedResp(msg, ErrorCode.IDEMPOTENCY_CONFLICT);
            }
        }
        msg.setServerMsgId(existing.getServerMsgId());
        if (existing.getSendTime() != null && existing.getSendTime() > 0L) {
            msg.setSendTime(existing.getSendTime());
            msg.setCreateTime(existing.getSendTime());
        }
        long acceptedAt = existing.getSendTime() != null && existing.getSendTime() > 0L
                ? existing.getSendTime()
                : System.currentTimeMillis();
        long recordedAcceptedAt = messageSendInboxStore.markAccepted(
                inboxKey,
                payloadFingerprint,
                existing.getServerMsgId(),
                acceptedAt).acceptedAt();
        return buildResp(msg, true, recordedAcceptedAt > 0L ? recordedAcceptedAt : acceptedAt, ErrorCode.SUCCESS);
    }

    private boolean matchesPersistedPayload(Message incoming, MessageSlot persisted) {
        Integer incomingChatType = incoming.getChatType() == null ? null : incoming.getChatType().getCode();
        Integer incomingContentType = incoming.getContentType() == null ? null : incoming.getContentType().getCode();
        if (!Objects.equals(incomingChatType, persisted.getSessionType())
                || !Objects.equals(incomingContentType, persisted.getContentType())
                || !Objects.equals(normalizeBlank(incoming.getReceiverId()), normalizeBlank(persisted.getReceiverId()))
                || !Objects.equals(normalizeBlank(incoming.getGroupId()), normalizeBlank(persisted.getGroupId()))) {
            return false;
        }
        byte[] persistedContent = toBytes(persisted.getContent());
        byte[] incomingContent = incoming.getContent() == null ? new byte[0] : incoming.getContent();
        return Arrays.equals(incomingContent, persistedContent);
    }

    private byte[] toBytes(Object value) {
        if (value == null) {
            return new byte[0];
        }
        if (value instanceof byte[] bytes) {
            return bytes;
        }
        if (value instanceof String text) {
            return text.getBytes(StandardCharsets.UTF_8);
        }
        return new byte[0];
    }

    private String normalizeBlank(String value) {
        return value == null || value.isBlank() ? "" : value;
    }

    private SendMessageResp checkMessagePermission(
            Message message,
            String conversationId,
            MessageOptions options) {
        if (message.getChatType() == ChatType.GROUP) {
            return checkGroupChatPermission(message);
        }
        if (requiresPermissionCheck(message, options)) {
            return checkSingleChatPermission(message, conversationId, options);
        }
        return null;
    }

    private SendMessageResp checkGroupChatPermission(Message message) {
        if (message.getGroupId() == null || message.getGroupId().isBlank()) {
            return rejectedResp(message, ErrorCode.INVALID_PARAM);
        }
        GroupMessageSendPermissionService permissionService =
                groupMessageSendPermissionSupplier == null ? null : groupMessageSendPermissionSupplier.get();
        if (permissionService == null) {
            return rejectedResp(message, ErrorCode.INTERNAL_ERROR);
        }
        GroupMessageSendPermissionRequest request = new GroupMessageSendPermissionRequest();
        request.setGroupId(message.getGroupId());
        request.setSenderIds(List.of(message.getSenderId()));
        GroupMessageSendPermissionResult result = permissionService.check(request);
        GroupMessageSendPermissionDecision decision =
                result == null ? null : result.decisionFor(message.getSenderId());
        if (result == null || decision == null) {
            return rejectedResp(message, ErrorCode.INTERNAL_ERROR);
        }
        if (!decision.isAllowed()) {
            return rejectedResp(message, groupPermissionError(decision.permission()));
        }
        if (result.getGroupType() == null) {
            return rejectedResp(message, ErrorCode.INTERNAL_ERROR);
        }
        return null;
    }

    private ErrorCode groupPermissionError(GroupSendPermissionCode permission) {
        return switch (permission) {
            case GROUP_NOT_FOUND -> ErrorCode.GROUP_NOT_FOUND;
            case GROUP_DISBANDED, GROUP_BANNED -> ErrorCode.GROUP_UNAVAILABLE;
            case NOT_MEMBER -> ErrorCode.GROUP_NOT_MEMBER;
            case MEMBER_MUTED -> ErrorCode.GROUP_MEMBER_MUTED;
            case INVALID_REQUEST -> ErrorCode.INVALID_PARAM;
            case ALLOWED -> ErrorCode.SUCCESS;
        };
    }

    private void releaseAfterFailure(
            String inboxKey,
            String ownerToken,
            RuntimeException originalFailure) {
        try {
            messageSendInboxStore.release(inboxKey, ownerToken);
        } catch (RuntimeException releaseFailure) {
            // 释放失败时租约仍会自动过期；保留原始故障，避免基础设施清理异常掩盖业务异常。
            originalFailure.addSuppressed(releaseFailure);
        }
    }

    private boolean requiresPermissionCheck(Message msg, MessageOptions options) {
        if (options.getNotification() != null && options.getNotification()) {
            return false;
        }
        return msg.getChatType() == ChatType.PRIVATE;
    }

    private SendMessageResp checkSingleChatPermission(
            Message req,
            String conversationId,
            MessageOptions options) {
        MessageSendPermissionService permissionService =
                messageSendPermissionSupplier == null ? null : messageSendPermissionSupplier.get();
        if (permissionService == null) {
            return rejectedResp(req);
        }
        MessageSendPermissionRequest request = new MessageSendPermissionRequest();
        request.setSenderId(req.getSenderId());
        request.setReceiverId(req.getReceiverId());
        request.setConversationId(conversationId);
        MessageSendPermissionResult permission = permissionService.check(request);

        if (permission == null || permission.isBlockedByReceiver()) {
            return rejectedResp(req);
        }

        ReceiveOption globalOpt = ReceiveOption.fromCode(permission.getGlobalReceiveOption());
        if (globalOpt == ReceiveOption.BLOCK) {
            return rejectedResp(req);
        }
        if (globalOpt == ReceiveOption.DO_NOT_DISTURB) {
            options.setNeedOfflinePush(false);
        }

        ReceiveOption convOpt = ReceiveOption.fromCode(permission.getConversationReceiveOption());
        if (convOpt == ReceiveOption.BLOCK && !MessageOptionPolicy.isReadReceipt(req.getContentType())) {
            return rejectedResp(req);
        }
        if (convOpt == ReceiveOption.DO_NOT_DISTURB) {
            options.setNeedOfflinePush(false);
        }

        return null;
    }

    private static SendMessageResp buildResp(
            Message msg,
            boolean accepted,
            long acceptedAt,
            ErrorCode errorCode) {
        SendMessageResp resp = new SendMessageResp();
        resp.setAccepted(accepted);
        ErrorCode stableError = accepted ? ErrorCode.SUCCESS : errorCode;
        resp.setErrorCode(stableError.getCode());
        resp.setErrorMessage(stableError.getDesc());
        if (accepted) {
            resp.setAcceptedAt(acceptedAt);
        }
        resp.setClientMsgId(msg.getClientMsgId());
        resp.setServerMsgId(msg.getServerMsgId());
        return resp;
    }

    private static SendMessageResp rejectedResp(Message msg) {
        return rejectedResp(msg, ErrorCode.MSG_SEND_FAILED);
    }

    private static SendMessageResp rejectedResp(Message msg, ErrorCode errorCode) {
        return buildResp(msg, false, 0L, errorCode);
    }

    private static void recordSendOutcome(String result, long startedAtNanos) {
        ImMetrics.messageStageLatency(OpsConstants.STAGE_GATEWAY_INGRESS, System.nanoTime() - startedAtNanos);
        ImMetrics.chatSend(result);
    }

    private static String failureResult(Throwable throwable, String fallback) {
        for (Throwable current = throwable; current != null; current = current.getCause()) {
            if (current instanceof TimeoutException) {
                return OpsConstants.RESULT_TIMEOUT;
            }
            if (current instanceof RejectedExecutionException) {
                return OpsConstants.RESULT_REJECTED;
            }
        }
        return fallback;
    }

    private static String sendResult(SendMessageResp resp) {
        if (resp == null) {
            return OpsConstants.RESULT_INTERNAL_ERROR;
        }
        if (resp.isAccepted()) {
            return OpsConstants.RESULT_ACCEPTED;
        }
        int code = resp.getErrorCode();
        if (code == ErrorCode.MSG_CONTENT_BLOCKED.getCode()) {
            return OpsConstants.RESULT_CONTENT_BLOCKED;
        }
        if (code == ErrorCode.INVALID_PARAM.getCode()) {
            return OpsConstants.RESULT_INVALID_PARAM;
        }
        if (code == ErrorCode.INTERNAL_ERROR.getCode()) {
            return OpsConstants.RESULT_INTERNAL_ERROR;
        }
        if (code == ErrorCode.GROUP_NOT_MEMBER.getCode()
                || code == ErrorCode.GROUP_MEMBER_MUTED.getCode()
                || code == ErrorCode.GROUP_UNAVAILABLE.getCode()
                || code == ErrorCode.GROUP_NOT_FOUND.getCode()) {
            return OpsConstants.RESULT_PERMISSION_DENIED;
        }
        return OpsConstants.RESULT_REJECTED;
    }
}
