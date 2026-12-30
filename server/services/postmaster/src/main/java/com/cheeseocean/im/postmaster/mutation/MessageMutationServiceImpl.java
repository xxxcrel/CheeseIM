package com.cheeseocean.im.postmaster.mutation;

import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.dto.conversation.MemberVersionRange;
import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.dto.message.MessageMutationResult;
import com.cheeseocean.im.common.api.dto.message.MessageMutationSyncResult;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.enums.MessageMutationTypeEnum;
import com.cheeseocean.im.common.api.message.MessageMutationService;
import com.cheeseocean.im.common.api.permission.ConversationPermissionRequest;
import com.cheeseocean.im.common.api.permission.ConversationPermissionService;
import com.cheeseocean.im.common.api.permission.PermissionCheckResult;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import com.cheeseocean.im.common.core.concurrent.DaemonThreadFactory;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageMutation;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.postmaster.service.GroupMembershipFacade;
import jakarta.annotation.PreDestroy;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 撤回 mutation 的服务端真相实现。
 *
 * <p>在写 overlay 前以服务端 mapping 验证目标消息、会话、发送者和服务端发送时间，
 * 因此客户端无法通过伪造时间或会话 ID 扩大撤回权限。
 *
 * @author xxxcrel
 */
@DubboService(retries = 0)
public class MessageMutationServiceImpl implements MessageMutationService {

    private static final int DEFAULT_SYNC_LIMIT = 100;
    private static final int MAX_SYNC_LIMIT = 200;
    private static final int ASYNC_NOTIFY_TARGET_THRESHOLD = 16;
    private static final String REVOKED_SUFFIX = ":REVOKED";

    private final MessageHistoryRepository messageHistoryRepository;
    private final PostMasterMessageMutationProperties mutationProperties;
    private final long fallbackRevokeWindowMillis;
    private final GroupMembershipFacade groupMembershipFacade;
    private final ExecutorService asyncNotifyExecutor;

    @DubboReference(check = false)
    private ConversationPermissionService conversationPermissionService;

    @DubboReference(check = false, retries = 0)
    private ControlNotificationDispatcher controlNotificationDispatcher;

    @Autowired
    public MessageMutationServiceImpl(
            MessageHistoryRepository messageHistoryRepository,
            ObjectProvider<PostMasterMessageMutationProperties> mutationPropertiesProvider,
            @Value("${cheeseim.message-mutation.revoke-window-seconds:120}") long revokeWindowSeconds,
            GroupMembershipFacade groupMembershipFacade) {
        this.messageHistoryRepository = messageHistoryRepository;
        this.mutationProperties = mutationPropertiesProvider == null ? null : mutationPropertiesProvider.getIfAvailable();
        this.fallbackRevokeWindowMillis = Math.max(1L, revokeWindowSeconds) * 1_000L;
        this.groupMembershipFacade = groupMembershipFacade;
        this.asyncNotifyExecutor = new ThreadPoolExecutor(
                2,
                8,
                60L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(2_000),
                new DaemonThreadFactory("revoke-notify-"),
                new ThreadPoolExecutor.AbortPolicy());
    }

    public MessageMutationServiceImpl(
            MessageHistoryRepository messageHistoryRepository,
            long revokeWindowSeconds,
            GroupMembershipFacade groupMembershipFacade) {
        this(messageHistoryRepository, null, revokeWindowSeconds, groupMembershipFacade);
    }

    @PreDestroy
    public void shutdown() {
        asyncNotifyExecutor.shutdown();
    }

    @Override
    public MessageMutationResult revoke(
            String operatorUserId, String conversationId,
            String serverMsgId, String reason) {
        if (isBlank(operatorUserId) || isBlank(conversationId) || isBlank(serverMsgId)) {
            return MessageMutationResult.rejected(ErrorCode.INVALID_PARAM);
        }
        AccessCheckOutcome access = checkConversationAccess(operatorUserId, conversationId);
        if (access.errorCode() != ErrorCode.SUCCESS) {
            return MessageMutationResult.rejected(access.errorCode());
        }

        MessageIdMapping mapping = messageHistoryRepository.findMappingByServerMessageId(serverMsgId);
        if (mapping == null) {
            return MessageMutationResult.rejected(ErrorCode.MESSAGE_NOT_FOUND);
        }
        if (!conversationId.equals(mapping.getConversationId())) {
            CommonLoggers.POSTMASTER.debug(
                    "event=revoke_conversation_mismatch serverMsgId={} requestedConversationId={}",
                    serverMsgId, conversationId);
            return MessageMutationResult.rejected(ErrorCode.MESSAGE_NOT_FOUND);
        }
        if (!operatorUserId.equals(mapping.getSenderId())) {
            return MessageMutationResult.rejected(ErrorCode.MESSAGE_REVOKE_FORBIDDEN);
        }
        long effectiveRevokeWindowMillis = mutationProperties != null
                ? Math.max(1L, mutationProperties.getRevokeWindowSeconds()) * 1_000L
                : fallbackRevokeWindowMillis;
        if (mapping.getSendTime() == null || System.currentTimeMillis() - mapping.getSendTime() > effectiveRevokeWindowMillis) {
            return MessageMutationResult.rejected(ErrorCode.MESSAGE_REVOKE_WINDOW_EXPIRED);
        }

        String mutationId = serverMsgId + REVOKED_SUFFIX;
        MessageMutation existing = messageHistoryRepository.findMutationById(mutationId);
        if (existing != null) {
            return notifyOnline(toResult(existing));
        }

        Instant now = Instant.now();
        MessageMutation pending = new MessageMutation();
        pending.setId(mutationId);
        pending.setServerMsgId(serverMsgId);
        pending.setConversationId(conversationId);
        pending.setMutationType(MessageMutationTypeEnum.REVOKED.getCode());
        pending.setOperatorUserId(operatorUserId);
        pending.setOperatorName(operatorUserId);
        pending.setTargetSenderId(mapping.getSenderId());
        pending.setTargetSenderName(mapping.getSenderId());
        pending.setReason(normalizeReason(reason));
        pending.setMutationVersion(now.toEpochMilli());
        pending.setCreatedAt(now);
        MessageMutation mutation = messageHistoryRepository.upsertMutation(pending);
        return mutation == null
                ? MessageMutationResult.rejected(ErrorCode.MESSAGE_MUTATION_CONFLICT)
                : notifyOnline(toResult(mutation));
    }

    @Override
    public MessageMutationSyncResult sync(
            String userId, String conversationId,
            long afterCreatedAt, String afterMutationId, int limit) {
        if (isBlank(userId) || isBlank(conversationId)) {
            return MessageMutationSyncResult.rejected(ErrorCode.INVALID_PARAM);
        }
        AccessCheckOutcome access = checkConversationAccess(userId, conversationId);
        if (access.errorCode() != ErrorCode.SUCCESS) {
            return MessageMutationSyncResult.rejected(access.errorCode());
        }

        long cursorMillis = Math.max(0L, afterCreatedAt);
        Instant cursorTime = Instant.ofEpochMilli(cursorMillis);
        int pageSize = effectiveLimit(limit);
        PermissionCheckResult permission = access.permission();
        long minSeq = Math.max(0L, permission.getMinSeq());
        List<MemberVersionRange> visibleVersionRanges = capVisibleVersionRanges(
                conversationId, permission.getVisibleVersionRanges());
        if (visibleVersionRanges != null && visibleVersionRanges.isEmpty()) {
            return MessageMutationSyncResult.succeeded(List.of(), cursorMillis, afterMutationId, false);
        }

        MessageHistoryRepository.MutationScanSlice slice = messageHistoryRepository.findMutationsAfterAuthorized(
                conversationId, cursorTime, afterMutationId, pageSize, minSeq, visibleVersionRanges);
        if (slice == null) {
            return MessageMutationSyncResult.rejected(ErrorCode.SERVICE_UNAVAILABLE);
        }
        List<MessageMutation> docs = slice.mutations() == null ? List.of() : slice.mutations();
        List<MessageMutationResult> mutations = new ArrayList<>(docs.size());
        for (MessageMutation doc : docs) {
            mutations.add(toResult(doc));
        }
        long nextCreatedAt = slice.nextCreatedAt() == null ? cursorMillis : slice.nextCreatedAt().toEpochMilli();
        String nextMutationId = slice.nextMutationId() == null ? afterMutationId : slice.nextMutationId();
        return MessageMutationSyncResult.succeeded(mutations, nextCreatedAt, nextMutationId, slice.hasMore());
    }

    private List<MemberVersionRange> capVisibleVersionRanges(
            String conversationId,
            List<MemberVersionRange> rawRanges) {
        if (rawRanges == null || rawRanges.isEmpty() || !conversationId.startsWith("g:") || groupMembershipFacade == null) {
            return rawRanges;
        }
        String groupId = conversationId.substring(2);
        Group group;
        try {
            group = groupMembershipFacade.loadGroup(groupId);
        } catch (RuntimeException exception) {
            CommonLoggers.POSTMASTER.warn(
                    "event=mutation_sync_group_version_lookup_failed conversationId={} exception={}",
                    conversationId, exception.getClass().getSimpleName());
            return rawRanges;
        }
        if (group == null || group.getMembershipVersion() <= 0L) {
            return rawRanges;
        }
        long currentExclusiveUpper = group.getMembershipVersion() == Long.MAX_VALUE
                ? Long.MAX_VALUE
                : group.getMembershipVersion() + 1L;
        List<MemberVersionRange> capped = new ArrayList<>(rawRanges.size());
        for (MemberVersionRange range : rawRanges) {
            if (range == null || range.getJoinedVersion() <= 0L) {
                continue;
            }
            long upper = Math.min(range.getLeftVersionExclusive(), currentExclusiveUpper);
            if (upper > range.getJoinedVersion()) {
                capped.add(new MemberVersionRange(range.getJoinedVersion(), upper));
            }
        }
        return capped;
    }

    private MessageMutationResult toResult(MessageMutation mutation) {
        return MessageMutationResult.succeeded(
                mutation.getId(),
                mutation.getConversationId(),
                mutation.getServerMsgId(),
                mutation.getOperatorUserId(),
                mutation.getOperatorName(),
                mutation.getTargetSenderId(),
                mutation.getTargetSenderName(),
                mutation.getCreatedAt() == null ? 0L : mutation.getCreatedAt().toEpochMilli(),
                mutation.getMutationVersion() == null ? 0L : mutation.getMutationVersion(),
                mutation.getReason());
    }

    private MessageMutationResult notifyOnline(MessageMutationResult result) {
        if (result == null || !result.isSuccess()) {
            return result;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("conversationId", result.getConversationId());
        body.put("serverMsgId", result.getServerMsgId());
        body.put("operatorUserId", result.getOperatorUserId());
        body.put("operatorName", result.getOperatorName());
        body.put("targetSenderId", result.getTargetSenderId());
        body.put("targetSenderName", result.getTargetSenderName());
        body.put("revokedAt", result.getRevokedAt());
        body.put("mutationVersion", result.getMutationVersion());
        List<String> targets = notificationTargets(result.getConversationId());
        if (controlNotificationDispatcher == null || targets.isEmpty()) {
            return result;
        }
        String deliveryId = "revoke:" + result.getMutationId();
        Runnable dispatchTask = () -> dispatchPartition(targets, deliveryId, body);
        // 大群撤回将在线投递卸载至有界异步池，避免数百成员在线通知阻塞撤回 RPC；离线端经 MessageMutationService.sync 恢复。
        if (targets.size() > ASYNC_NOTIFY_TARGET_THRESHOLD) {
            try {
                asyncNotifyExecutor.execute(dispatchTask);
            } catch (RejectedExecutionException ignored) {
                // 在线通知仅作低延迟加速，离线与重连客户端通过 im_message_mutation 同步收敛。
            }
        } else {
            dispatchTask.run();
        }
        return result;
    }

    private boolean dispatchPartition(List<String> targets, String deliveryId, Map<String, Object> body) {
        if (targets == null || targets.isEmpty()) {
            return false;
        }
        ServerEnvelope envelope = ServerEnvelope.of(CommandType.CHAT_REVOKE, deliveryId, body);
        List<ControlNotificationReq> requests = new ArrayList<>(targets.size());
        for (String userId : targets) {
            if (userId != null && !userId.isBlank()) {
                ControlNotificationReq request = new ControlNotificationReq();
                request.setUserId(userId);
                request.setEnvelope(envelope);
                request.setDeliveryId(deliveryId);
                requests.add(request);
            }
        }
        if (requests.isEmpty()) {
            return false;
        }
        if (requests.size() > 1) {
            try {
                List<Boolean> batchResults = controlNotificationDispatcher.dispatchBatch(requests);
                if (batchResults != null && batchResults.size() == requests.size()) {
                    boolean allAccepted = true;
                    for (Boolean accepted : batchResults) {
                        allAccepted &= Boolean.TRUE.equals(accepted);
                    }
                    return allAccepted;
                }
            } catch (RuntimeException ignored) {
                return false;
            }
        }
        boolean allAccepted = true;
        for (ControlNotificationReq request : requests) {
            try {
                allAccepted &= controlNotificationDispatcher.dispatch(request);
            } catch (RuntimeException ignored) {
                allAccepted = false;
            }
        }
        return allAccepted;
    }

    private List<String> notificationTargets(String conversationId) {
        if (conversationId == null) {
            return List.of();
        }
        if (conversationId.startsWith("s:")) {
            String[] parts = conversationId.split(":", 3);
            return parts.length == 3 ? List.of(parts[1], parts[2]) : List.of();
        }
        if (!conversationId.startsWith("g:") || groupMembershipFacade == null) {
            return List.of();
        }
        try {
            String groupId = conversationId.substring(2);
            if (groupMembershipFacade.loadGroupType(groupId) == GroupTypeEnum.SUPER_GROUP) {
                return List.of();
            }
            List<String> members = groupMembershipFacade.loadGroupMembers(groupId);
            return members == null ? List.of() : new ArrayList<>(members);
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }

    private AccessCheckOutcome checkConversationAccess(String userId, String conversationId) {
        if (conversationPermissionService == null) {
            return new AccessCheckOutcome(ErrorCode.SERVICE_UNAVAILABLE, null);
        }
        try {
            ConversationPermissionRequest request = new ConversationPermissionRequest();
            request.setUserId(userId);
            request.setConversationId(conversationId);
            PermissionCheckResult result = conversationPermissionService.check(request);
            if (result == null) {
                return new AccessCheckOutcome(ErrorCode.SERVICE_UNAVAILABLE, null);
            }
            return result.isAllowed()
                    ? new AccessCheckOutcome(ErrorCode.SUCCESS, result)
                    : new AccessCheckOutcome(ErrorCode.CONVERSATION_ACCESS_DENIED, null);
        } catch (RuntimeException exception) {
            CommonLoggers.POSTMASTER.warn(
                    "event=conversation_permission_check_failed conversationId={} exception={}",
                    conversationId, exception.getClass().getSimpleName());
            return new AccessCheckOutcome(ErrorCode.SERVICE_UNAVAILABLE, null);
        }
    }

    private record AccessCheckOutcome(ErrorCode errorCode, PermissionCheckResult permission) {
    }

    private int effectiveLimit(int limit) {
        if (limit <= 0) {
            return DEFAULT_SYNC_LIMIT;
        }
        return Math.min(limit, MAX_SYNC_LIMIT);
    }

    private String normalizeReason(String reason) {
        return isBlank(reason) ? null : reason.trim();
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
