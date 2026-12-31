package com.cheeseocean.im.common.core.send;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.dto.message.SendMessageReq;
import com.cheeseocean.im.common.api.dto.message.SendMessageResp;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.GroupSendPermissionCode;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionDecision;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionRequest;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionResult;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionService;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionRequest;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionResult;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionService;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import com.cheeseocean.im.common.core.ops.OpsEmergencyGuard;
import com.cheeseocean.im.common.core.util.ConversationIdUtil;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 无状态消息发送核心编排管线，供 {@code postoffice} 本地直调与 {@code postmaster} 导出
 * {@code MessageSender} RPC（承接 S2S 代发与系统通知）。
 *
 * <p>核心不变量：仅依赖 common-core port，不耦合任何存储引擎或中间件具体实现；
 * 严格执行确定性消息身份计算、远期持久映射恢复、内容过滤与权限聚合校验，并在拿到 broker ACK 后返回受理结果。</p>
 *
 * @author xxxcrel
 */
public class MessageSendPipeline {

    private final IngressMessagePublisher ingressMessagePublisher;
    private final MessageHistoryRepository messageHistoryRepository;
    private final Supplier<MessageSendPermissionService> messageSendPermissionSupplier;
    private final Supplier<GroupMessageSendPermissionService> groupMessageSendPermissionSupplier;
    private final MessageContentFilter messageContentFilter;
    private final OpsEmergencyGuard emergencyGuard;
    private final Function<MessageSendPermissionRequest, CompletableFuture<MessageSendPermissionResult>>
            asyncSingleChatPermissionChecker;

    private MessageSendPipeline(
            IngressMessagePublisher ingressMessagePublisher,
            MessageHistoryRepository messageHistoryRepository,
            Supplier<MessageSendPermissionService> messageSendPermissionSupplier,
            Supplier<GroupMessageSendPermissionService> groupMessageSendPermissionSupplier,
            MessageContentFilter messageContentFilter,
            OpsEmergencyGuard emergencyGuard,
            Function<MessageSendPermissionRequest, CompletableFuture<MessageSendPermissionResult>>
                    asyncSingleChatPermissionChecker) {
        this.ingressMessagePublisher = Objects.requireNonNull(
                ingressMessagePublisher, "ingressMessagePublisher must not be null");
        this.messageHistoryRepository = messageHistoryRepository;
        this.messageSendPermissionSupplier = messageSendPermissionSupplier;
        this.groupMessageSendPermissionSupplier = groupMessageSendPermissionSupplier;
        this.messageContentFilter = messageContentFilter;
        this.emergencyGuard = emergencyGuard;
        this.asyncSingleChatPermissionChecker = asyncSingleChatPermissionChecker;
    }

    /**
     * 构造网关模式发送管线。
     *
     * <p>网关节点不直连 {@link MessageHistoryRepository}；幂等与载荷冲突检测由确定性
     * {@code serverMsgId}、{@code payloadFingerprint} 与下游历史存储唯一索引共同收敛。</p>
     */
    public static MessageSendPipeline forGateway(
            IngressMessagePublisher ingressMessagePublisher,
            Supplier<MessageSendPermissionService> messageSendPermissionSupplier,
            Supplier<GroupMessageSendPermissionService> groupMessageSendPermissionSupplier,
            MessageContentFilter messageContentFilter,
            OpsEmergencyGuard emergencyGuard) {
        return forGateway(
                ingressMessagePublisher,
                messageSendPermissionSupplier,
                groupMessageSendPermissionSupplier,
                messageContentFilter,
                emergencyGuard,
                null);
    }

    /**
     * 构造支持单聊异步权限校验阶段（如微批权限校验器）的网关模式发送管线。
     *
     * <p>当 {@code asyncSingleChatPermissionChecker} 非空时，{@link #sendMessageAsync} 在完成本地前置校验与
     * 内容过滤后，会以非阻塞 Future 串联单聊权限判定与入口队列发布，避免在同步发送准备线程内阻塞等待远程权限。</p>
     */
    public static MessageSendPipeline forGateway(
            IngressMessagePublisher ingressMessagePublisher,
            Supplier<MessageSendPermissionService> messageSendPermissionServiceSupplier,
            Supplier<GroupMessageSendPermissionService> groupMessageSendPermissionServiceSupplier,
            MessageContentFilter messageContentFilter,
            OpsEmergencyGuard emergencyGuard,
            Function<MessageSendPermissionRequest, CompletableFuture<MessageSendPermissionResult>>
                    asyncSingleChatPermissionChecker) {
        return new MessageSendPipeline(
                ingressMessagePublisher,
                null,
                messageSendPermissionServiceSupplier,
                groupMessageSendPermissionServiceSupplier,
                messageContentFilter,
                emergencyGuard,
                asyncSingleChatPermissionChecker);
    }

    /**
     * 构造 S2S / 远期历史恢复模式发送管线。
     *
     * <p>要求显式装配 {@link MessageHistoryRepository}，在入队前先回查持久映射，
     * 复用既有 {@code serverMsgId} 与 {@code sendTime} 并检测载荷冲突。</p>
     */
    public static MessageSendPipeline forDurableRecovery(
            IngressMessagePublisher ingressMessagePublisher,
            MessageHistoryRepository messageHistoryRepository,
            Supplier<MessageSendPermissionService> messageSendPermissionSupplier,
            Supplier<GroupMessageSendPermissionService> groupMessageSendPermissionSupplier,
            MessageContentFilter messageContentFilter,
            OpsEmergencyGuard emergencyGuard) {
        Objects.requireNonNull(
                messageHistoryRepository,
                "messageHistoryRepository must not be null for durable recovery mode");
        return new MessageSendPipeline(
                ingressMessagePublisher,
                messageHistoryRepository,
                messageSendPermissionSupplier,
                groupMessageSendPermissionSupplier,
                messageContentFilter,
                emergencyGuard,
                null);
    }

    /**
     * 同步发送消息。
     *
     * <p><b>入参所有权契约：</b>管线会原地覆写 {@code req.getMsg()} 上的服务端权威字段
     * （{@code serverMsgId}、{@code sendTime}、{@code createTime}、{@code conversationId}、
     * {@code payloadFingerprint}、{@code membershipVersion}、{@code options} 及缺失时的
     * {@code gatewayRecvAtMs}）。在本次调用返回前，调用方不得并发读取、修改或复用该
     * {@link Message} 及其可变集合/字节数组。</p>
     *
     * @param req 发送请求
     * @return 发送受理或拒绝结果
     */
    public SendMessageResp sendMessage(SendMessageReq req) {
        long startedAtNanos = ImMetrics.startTimer();
        String result = OpsConstants.RESULT_INTERNAL_ERROR;
        try {
            PreparedSend prepared = prepareSend(req);
            if (prepared instanceof ImmediateResult immediate) {
                result = sendResult(immediate.response());
                return immediate.response();
            }
            ReadyToPublish ready = (ReadyToPublish) prepared;
            try {
                ingressMessagePublisher.publish(ready.message());
            } catch (RuntimeException exception) {
                result = failureResult(exception, OpsConstants.RESULT_QUEUE_FAILED);
                throw exception;
            }
            SendMessageResp resp = buildAcceptedAfterBrokerAck(ready);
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
     * 异步发送消息：前置身份计算、内容过滤与权限校验在调用方线程顺序完成（保证同连接入队 FIFO），
     * 仅将入口队列写入与 broker ACK 后的响应构造解耦为非阻塞 Future。
     *
     * <p><b>入参所有权契约：</b>管线会原地覆写 {@code req.getMsg()} 上的服务端权威字段
     * （{@code serverMsgId}、{@code sendTime}、{@code createTime}、{@code conversationId}、
     * {@code payloadFingerprint}、{@code membershipVersion}、{@code options} 及缺失时的
     * {@code gatewayRecvAtMs}）。在返回的 {@link CompletableFuture} 完成前，调用方不得复用、
     * 修改或并发读取该 {@link Message} 及其可变集合/字节数组。</p>
     *
     * @param req                发送请求
     * @param completionExecutor broker ACK 后的回调执行器，避免阻塞 Kafka producer I/O 线程
     */
    public CompletableFuture<SendMessageResp> sendMessageAsync(SendMessageReq req, Executor completionExecutor) {
        return sendMessageAsync(req, null, completionExecutor);
    }

    /**
     * 全链路异步发送消息：当提供独立 {@code prepareExecutor} 时，将前置过滤与权限校验
     * 从网关分片线程卸载至独立有界执行池，避免下游 RPC 抖动引发同分片队头阻塞。
     *
     * <p><b>入参所有权契约：</b>管线会在 {@code prepareExecutor} 与发布链路中原地覆写
     * {@code req.getMsg()} 上的服务端权威字段（{@code serverMsgId}、{@code sendTime}、
     * {@code createTime}、{@code conversationId}、{@code payloadFingerprint}、
     * {@code membershipVersion}、{@code options} 及缺失时的 {@code gatewayRecvAtMs}）。
     * 在返回的 {@link CompletableFuture} 完成前，调用方不得复用、修改或并发读取该
     * {@link Message} 及其可变集合/字节数组。</p>
     */
    public CompletableFuture<SendMessageResp> sendMessageAsync(
            SendMessageReq req,
            Executor prepareExecutor,
            Executor completionExecutor) {
        long startedAtNanos = ImMetrics.startTimer();
        AtomicReference<String> failureResult = new AtomicReference<>(OpsConstants.RESULT_INTERNAL_ERROR);
        CompletableFuture<SendMessageResp> future;
        try {
            if (asyncSingleChatPermissionChecker != null) {
                CompletableFuture<LocalPrepared> localFuture = prepareExecutor != null
                        ? CompletableFuture.supplyAsync(() -> prepareLocal(req), prepareExecutor)
                        : CompletableFuture.completedFuture(prepareLocal(req));
                future = localFuture
                        .thenCompose(this::checkPermissionAsync)
                        .thenCompose(prepared -> publishPreparedAsync(prepared, completionExecutor, failureResult));
            } else if (prepareExecutor != null) {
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
        if (prepared instanceof ImmediateResult immediate) {
            return CompletableFuture.completedFuture(immediate.response());
        }
        ReadyToPublish ready = (ReadyToPublish) prepared;

        CompletableFuture<Void> publishFuture;
        try {
            publishFuture = ingressMessagePublisher.publishAsync(ready.message());
        } catch (RuntimeException exception) {
            failureResult.set(OpsConstants.RESULT_QUEUE_FAILED);
            return CompletableFuture.failedFuture(exception);
        }
        if (publishFuture.isDone()) {
            return publishFuture.handle((ignored, throwable) -> finalizeAfterPublish(throwable, ready, failureResult));
        }
        Executor executor = completionExecutor != null ? completionExecutor : Runnable::run;
        return publishFuture.handleAsync(
                (ignored, throwable) -> finalizeAfterPublish(throwable, ready, failureResult), executor);
    }

    /**
     * 按固定时序执行发送前置编排：
     * <ol>
     *   <li>输入校验与紧急开关清理</li>
     *   <li>规范身份、静态指纹、确定性 {@code serverMsgId} 与服务端时间戳</li>
     *   <li>远期持久映射恢复（仅 durable recovery 模式）</li>
     *   <li>内容过滤与权限校验</li>
     *   <li>待发布封装</li>
     * </ol>
     */
    private PreparedSend prepareSend(SendMessageReq req) {
        LocalPrepared local = prepareLocal(req);
        if (local instanceof LocalImmediate immediate) {
            return new ImmediateResult(immediate.response());
        }
        return finishPermissionSync((LocalReadyForPermission) local);
    }

    private LocalPrepared prepareLocal(SendMessageReq req) {
        // 1. 输入校验与紧急开关清理
        Message msg = req == null ? null : req.getMsg();
        SendMessageResp validationRejection = validateAndSanitizeInput(msg);
        if (validationRejection != null) {
            return new LocalImmediate(validationRejection);
        }
        MessageOptions options = MessageOptionPolicy.fillDefaultOptions(msg);

        // 2. 规范身份、静态指纹、确定性 serverMsgId 与服务端时间戳
        SendIdentity identity = resolveIdentityAndFingerprint(msg);
        if (identity == null) {
            return new LocalImmediate(rejectedResp(msg, ErrorCode.INVALID_PARAM));
        }
        long nowMillis = System.currentTimeMillis();
        msg.setServerMsgId(identity.serverMsgId());
        msg.setSendTime(nowMillis);
        msg.setCreateTime(nowMillis);

        // 3. 远期持久映射恢复（仅 durable recovery 模式装配 messageHistoryRepository）
        SendMessageResp durableReplayResp = tryRecoverFromDurableMapping(
                msg, identity.conversationId(), identity.payloadFingerprint());
        if (durableReplayResp != null) {
            return new LocalImmediate(durableReplayResp);
        }

        // 4. 本地内容过滤（纯 CPU，先于远程权限判定拦截）
        if (messageContentFilter != null) {
            MessageContentFilter.FilterDecision decision =
                    messageContentFilter.evaluate(msg, identity.conversationId());
            if (decision != null && decision.isBlocked()) {
                msg.setServerMsgId(null);
                return new LocalImmediate(rejectedResp(msg, ErrorCode.MSG_CONTENT_BLOCKED));
            }
        }

        return new LocalReadyForPermission(msg, identity.conversationId(), options);
    }

    private CompletableFuture<PreparedSend> checkPermissionAsync(LocalPrepared local) {
        if (local instanceof LocalImmediate immediate) {
            return CompletableFuture.completedFuture(new ImmediateResult(immediate.response()));
        }
        LocalReadyForPermission ready = (LocalReadyForPermission) local;
        Message msg = ready.message();
        MessageOptions options = ready.options();
        if (msg.getChatType() == ChatType.PRIVATE && requiresPermissionCheck(msg, options)) {
            MessageSendPermissionRequest permRequest =
                    buildSingleChatPermissionRequest(msg, ready.conversationId());
            CompletableFuture<MessageSendPermissionResult> permFuture =
                    asyncSingleChatPermissionChecker.apply(permRequest);
            if (permFuture == null) {
                return CompletableFuture.completedFuture(
                        applySingleChatPermissionOutcome(msg, options, null));
            }
            return permFuture.thenApply(
                    permResult -> applySingleChatPermissionOutcome(msg, options, permResult));
        }
        return CompletableFuture.completedFuture(finishPermissionSync(ready));
    }

    private PreparedSend finishPermissionSync(LocalReadyForPermission ready) {
        SendMessageResp blocked = checkMessagePermission(
                ready.message(), ready.conversationId(), ready.options());
        if (blocked != null) {
            ready.message().setServerMsgId(null);
            blocked.setServerMsgId(null);
            return new ImmediateResult(blocked);
        }
        return new ReadyToPublish(ready.message());
    }

    private SendMessageResp validateAndSanitizeInput(Message msg) {
        if (msg == null) {
            return rejectedResp(new Message(), ErrorCode.INVALID_PARAM);
        }
        msg.setPayloadFingerprint(null);
        msg.setMembershipVersion(0L);
        if (msg.getClientMsgId() == null || msg.getClientMsgId().isBlank()
                || msg.getSenderId() == null || msg.getSenderId().isBlank()
                || msg.getChatType() == null) {
            return rejectedResp(msg, ErrorCode.INVALID_PARAM);
        }
        if (emergencyGuard != null) {
            if (emergencyGuard.isMaintenanceReadonly()) {
                return rejectedResp(msg, ErrorCode.SERVICE_MAINTENANCE);
            }
            if (msg.getChatType() == ChatType.GROUP && !emergencyGuard.isGroupChatSendEnabled()) {
                return rejectedResp(msg, ErrorCode.SERVICE_MAINTENANCE);
            }
        }
        if (msg.getGatewayRecvAtMs() <= 0L) {
            msg.setGatewayRecvAtMs(System.currentTimeMillis());
        }
        return null;
    }

    private SendIdentity resolveIdentityAndFingerprint(Message msg) {
        String conversationId;
        try {
            conversationId = ConversationIdUtil.buildCanonicalConversationId(msg);
        } catch (IllegalArgumentException exception) {
            return null;
        }
        // 只归一化客户端静态选项；动态权限对 needOfflinePush 的改写不能改变重试身份，并将原始指纹透传至队列。
        String payloadFingerprint = MessageSendFingerprint.payload(msg);
        msg.setPayloadFingerprint(payloadFingerprint);
        msg.setConversationId(conversationId);
        String serverMsgId = MessageSendFingerprint.deterministicServerMsgId(
                msg.getSenderId(),
                conversationId,
                msg.getClientMsgId());
        return new SendIdentity(conversationId, payloadFingerprint, serverMsgId);
    }

    private SendMessageResp finalizeAfterPublish(
            Throwable throwable, ReadyToPublish prepared, AtomicReference<String> failureResult) {
        if (throwable != null) {
            failureResult.set(OpsConstants.RESULT_QUEUE_FAILED);
            throw unwrapRuntime(throwable);
        }
        return buildAcceptedAfterBrokerAck(prepared);
    }

    private SendMessageResp buildAcceptedAfterBrokerAck(ReadyToPublish prepared) {
        ImMetrics.chatSendFirstAccepted();
        return acceptedResp(prepared.message(), System.currentTimeMillis());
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

    private record SendIdentity(
            String conversationId,
            String payloadFingerprint,
            String serverMsgId) {
    }

    private sealed interface LocalPrepared permits LocalImmediate, LocalReadyForPermission {
    }

    private record LocalImmediate(SendMessageResp response) implements LocalPrepared {
    }

    private record LocalReadyForPermission(
            Message message,
            String conversationId,
            MessageOptions options) implements LocalPrepared {
    }

    private sealed interface PreparedSend permits ImmediateResult, ReadyToPublish {
    }

    private record ImmediateResult(SendMessageResp response) implements PreparedSend {
    }

    private record ReadyToPublish(Message message) implements PreparedSend {
    }

    private SendMessageResp tryRecoverFromDurableMapping(
            Message msg,
            String conversationId,
            String payloadFingerprint) {
        if (messageHistoryRepository == null) {
            return null;
        }
        MessageIdMapping existing = messageHistoryRepository.findMappingByClientMessageId(
                conversationId, msg.getSenderId(), msg.getClientMsgId());
        if (existing == null || existing.getServerMsgId() == null || existing.getServerMsgId().isBlank()) {
            return null;
        }
        boolean hasStoredFingerprint = existing.getPayloadFingerprint() != null
                && !existing.getPayloadFingerprint().isBlank();
        if (hasStoredFingerprint) {
            if (!MessageSendFingerprint.matchesPersisted(payloadFingerprint, msg, existing, null)) {
                msg.setServerMsgId(null);
                return rejectedResp(msg, ErrorCode.IDEMPOTENCY_CONFLICT);
            }
        } else if (existing.getSeq() != null && existing.getSeq() > 0L) {
            MessageSlot slot = messageHistoryRepository.findSlot(conversationId, existing.getSeq());
            if (slot != null && !MessageSendFingerprint.matchesPersisted(payloadFingerprint, msg, existing, slot)) {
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
        return acceptedResp(msg, acceptedAt);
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
            return rejectedResp(message, ErrorCode.SERVICE_UNAVAILABLE);
        }
        GroupMessageSendPermissionRequest request = new GroupMessageSendPermissionRequest();
        request.setGroupId(message.getGroupId());
        request.setSenderIds(List.of(message.getSenderId()));
        GroupMessageSendPermissionResult result = permissionService.check(request);
        GroupMessageSendPermissionDecision decision =
                result == null ? null : result.decisionFor(message.getSenderId());
        if (result == null || decision == null) {
            return rejectedResp(message, ErrorCode.SERVICE_UNAVAILABLE);
        }
        if (!decision.isAllowed()) {
            return rejectedResp(message, groupPermissionError(decision.permission()));
        }
        if (result.getGroupType() == null) {
            return rejectedResp(message, ErrorCode.SERVICE_UNAVAILABLE);
        }
        return null;
    }

    private ErrorCode groupPermissionError(GroupSendPermissionCode permission) {
        if (permission == null) {
            return ErrorCode.SERVICE_UNAVAILABLE;
        }
        return switch (permission) {
            case GROUP_NOT_FOUND -> ErrorCode.GROUP_NOT_FOUND;
            case GROUP_DISBANDED, GROUP_BANNED -> ErrorCode.GROUP_UNAVAILABLE;
            case NOT_MEMBER -> ErrorCode.GROUP_NOT_MEMBER;
            case MEMBER_MUTED -> ErrorCode.GROUP_MEMBER_MUTED;
            case INVALID_REQUEST -> ErrorCode.INVALID_PARAM;
            case ALLOWED -> ErrorCode.INTERNAL_ERROR;
        };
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
            return rejectedResp(req, ErrorCode.SERVICE_UNAVAILABLE);
        }
        MessageSendPermissionRequest request = buildSingleChatPermissionRequest(req, conversationId);
        MessageSendPermissionResult permission = permissionService.check(request);
        PreparedSend outcome = applySingleChatPermissionOutcome(req, options, permission);
        return outcome instanceof ImmediateResult immediate ? immediate.response() : null;
    }

    private static MessageSendPermissionRequest buildSingleChatPermissionRequest(
            Message msg,
            String conversationId) {
        MessageSendPermissionRequest request = new MessageSendPermissionRequest();
        request.setSenderId(msg.getSenderId());
        request.setReceiverId(msg.getReceiverId());
        request.setConversationId(conversationId);
        return request;
    }

    private PreparedSend applySingleChatPermissionOutcome(
            Message msg,
            MessageOptions options,
            MessageSendPermissionResult permission) {
        if (permission == null) {
            return clearAndReject(msg, ErrorCode.SERVICE_UNAVAILABLE);
        }
        if (permission.isBlockedByReceiver()) {
            return clearAndReject(msg, ErrorCode.MSG_SEND_FAILED);
        }

        ReceiveOption globalOpt = ReceiveOption.fromCode(permission.getGlobalReceiveOption());
        if (globalOpt == ReceiveOption.BLOCK) {
            return clearAndReject(msg, ErrorCode.MSG_SEND_FAILED);
        }
        if (globalOpt == ReceiveOption.DO_NOT_DISTURB) {
            options.setNeedOfflinePush(false);
        }

        ReceiveOption convOpt = ReceiveOption.fromCode(permission.getConversationReceiveOption());
        if (convOpt == ReceiveOption.BLOCK) {
            return clearAndReject(msg, ErrorCode.MSG_SEND_FAILED);
        }
        if (convOpt == ReceiveOption.DO_NOT_DISTURB) {
            options.setNeedOfflinePush(false);
        }

        return new ReadyToPublish(msg);
    }

    private static ImmediateResult clearAndReject(Message msg, ErrorCode errorCode) {
        msg.setServerMsgId(null);
        SendMessageResp blocked = rejectedResp(msg, errorCode);
        blocked.setServerMsgId(null);
        return new ImmediateResult(blocked);
    }

    private static SendMessageResp acceptedResp(Message msg, long acceptedAt) {
        return SendMessageResp.accepted(msg.getClientMsgId(), msg.getServerMsgId(), acceptedAt);
    }

    private static SendMessageResp rejectedResp(Message msg, ErrorCode errorCode) {
        ErrorCode effective = (errorCode == null || errorCode == ErrorCode.SUCCESS)
                ? ErrorCode.INTERNAL_ERROR
                : errorCode;
        return SendMessageResp.rejected(effective, msg == null ? null : msg.getClientMsgId());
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
            if (current instanceof BusinessException businessException) {
                return classifyErrorCode(businessException.getErrorCode());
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
        if (code <= 0) {
            return OpsConstants.RESULT_INTERNAL_ERROR;
        }
        return ErrorCode.findByCode(code)
                .map(MessageSendPipeline::classifyErrorCode)
                .orElse(OpsConstants.RESULT_INTERNAL_ERROR);
    }

    private static String classifyErrorCode(ErrorCode errorCode) {
        if (errorCode == null || errorCode == ErrorCode.SUCCESS || errorCode == ErrorCode.INTERNAL_ERROR) {
            return OpsConstants.RESULT_INTERNAL_ERROR;
        }
        return switch (errorCode) {
            case SERVICE_MAINTENANCE -> OpsConstants.RESULT_MAINTENANCE;
            case SERVICE_UNAVAILABLE -> OpsConstants.RESULT_SERVICE_UNAVAILABLE;
            case MSG_CONTENT_BLOCKED -> OpsConstants.RESULT_CONTENT_BLOCKED;
            case INVALID_PARAM -> OpsConstants.RESULT_INVALID_PARAM;
            case GROUP_NOT_MEMBER, GROUP_MEMBER_MUTED, GROUP_UNAVAILABLE, GROUP_NOT_FOUND,
                    GROUP_PERMISSION_DENIED, CONVERSATION_ACCESS_DENIED, ACCESS_DENIED ->
                    OpsConstants.RESULT_PERMISSION_DENIED;
            default -> OpsConstants.RESULT_REJECTED;
        };
    }
}
