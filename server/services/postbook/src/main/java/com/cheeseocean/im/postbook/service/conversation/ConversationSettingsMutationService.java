package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.postbook.service.permission.ConversationPermissionServiceImpl;
import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.dto.conversation.SetConversationRequest;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.core.business.repository.ConversationDeliveryPreferenceRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.common.core.business.transaction.PersistenceTransactionExecutor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 会话视图生命周期与配置写路径协作者。
 *
 * <p>负责单聊/群聊视图创建、授权预检后的配置变更及删除，统一经 {@link PersistenceTransactionExecutor}
 * 执行多集合写入，并在提交后通过 {@link ConversationViewCache#evictAfterCommit} 失效缓存。</p>
 *
 * @author xxxcrel
 */
final class ConversationSettingsMutationService {

    private final UserConversationRepository stateRepository;
    private final ConversationVersionLogRepository versionLogRepository;
    private final ConversationDeliveryPreferenceRepository deliveryPreferenceRepository;
    private final ConversationPermissionServiceImpl accessPermissionService;
    private final PersistenceTransactionExecutor transactionExecutor;
    private final ConversationViewCache viewCache;

    ConversationSettingsMutationService(
            UserConversationRepository stateRepository,
            ConversationVersionLogRepository versionLogRepository,
            ConversationDeliveryPreferenceRepository deliveryPreferenceRepository,
            ConversationPermissionServiceImpl accessPermissionService,
            PersistenceTransactionExecutor transactionExecutor,
            ConversationViewCache viewCache) {
        this.stateRepository = stateRepository;
        this.versionLogRepository = versionLogRepository;
        this.deliveryPreferenceRepository = deliveryPreferenceRepository;
        this.accessPermissionService = accessPermissionService;
        this.transactionExecutor = Objects.requireNonNull(transactionExecutor, "transactionExecutor");
        this.viewCache = Objects.requireNonNull(viewCache, "viewCache");
    }

    void createSingleChatConversation(String senderId, String recvId, String conversationId, int conversationType) {
        ConversationViewCache.EvictPlan plan = new ConversationViewCache.EvictPlan();
        transactionExecutor.execute(() -> {
            if (conversationType == ChatType.PRIVATE.getCode()) {
                createParticipantConversation(
                        buildExplicitState(senderId, conversationId, conversationType, recvId), plan);
                createParticipantConversation(
                        buildExplicitState(recvId, conversationId, conversationType, senderId), plan);
            } else {
                createParticipantConversation(
                        buildExplicitState(recvId, conversationId, conversationType, senderId), plan);
            }
        });
        viewCache.evictAfterCommit(plan);
    }

    void createGroupChatConversations(String groupId, String conversationId, List<String> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return;
        }
        List<String> dedupedUserIds = userIds.stream()
                .filter(userId -> userId != null && !userId.isBlank())
                .collect(Collectors.collectingAndThen(
                        Collectors.toCollection(LinkedHashSet::new),
                        ArrayList::new));
        if (dedupedUserIds.isEmpty()) {
            return;
        }
        ConversationViewCache.EvictPlan plan = new ConversationViewCache.EvictPlan();
        transactionExecutor.execute(() -> {
            List<String> existingUserIds = stateRepository.findExistingOwnerUserIds(dedupedUserIds, conversationId);
            Set<String> existingUserIdSet = new HashSet<>(existingUserIds);
            List<UserConversation> toCreate = new ArrayList<>();
            for (String userId : dedupedUserIds) {
                if (!existingUserIdSet.contains(userId)) {
                    toCreate.add(buildExplicitState(userId, conversationId, ChatType.GROUP.getCode(), groupId));
                }
            }
            if (toCreate.isEmpty()) {
                return;
            }
            // 单次批量幂等插入所有缺失会话，并批量写入版本日志，消除 500 人建群时的 O(N) 串行事务往返。
            stateRepository.createIfAbsentBatch(toCreate);
            List<String> createdOwnerIds = new ArrayList<>(toCreate.size());
            for (UserConversation conversation : toCreate) {
                createdOwnerIds.add(conversation.getOwnerUserId());
                plan.addDetail(conversation.getOwnerUserId(), conversation.getConversationId());
                plan.addConversationIdsUser(conversation.getOwnerUserId());
            }
            versionLogRepository.appendBatch(createdOwnerIds, conversationId, ConversationVersionOperation.INSERT);
            plan.addNotReceiveConversation(conversationId);
        });
        viewCache.evictAfterCommit(plan);
    }

    /**
     * 只更新已有且当前授权的视图；在任何持久化副作用前整体预检 owner/type/target/receiveOpt。
     */
    void setConversations(List<String> userIds, SetConversationRequest request) {
        if (userIds == null || userIds.isEmpty() || request == null || isBlank(request.getConversationId())) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        List<String> owners = new ArrayList<>(new LinkedHashSet<>(userIds));
        for (String userId : owners) {
            if (!accessPermissionService.canAccess(userId, request.getConversationId())) {
                throw new BusinessException(ErrorCode.CONVERSATION_ACCESS_DENIED);
            }
            UserConversation existing = stateRepository.findOne(userId, request.getConversationId());
            if (existing == null) {
                throw new BusinessException(ErrorCode.CONVERSATION_ACCESS_DENIED);
            }
            existing = viewCache.authorizedCopy(userId, request.getConversationId(), existing);
            if ((request.getConversationType() != 0 && request.getConversationType() != existing.getChatType())
                    || (!isBlank(request.getTargetId()) && !Objects.equals(request.getTargetId(), existing.getTargetId()))) {
                throw new BusinessException(ErrorCode.INVALID_PARAM);
            }
        }
        if (request.getRecvMsgOpt() != null) {
            try {
                ReceiveOption.fromCode(request.getRecvMsgOpt());
            } catch (IllegalArgumentException exception) {
                throw new BusinessException(ErrorCode.INVALID_PARAM);
            }
        }
        Map<String, Object> fields = buildUpdateFields(request);
        ConversationViewCache.EvictPlan plan = new ConversationViewCache.EvictPlan();
        transactionExecutor.execute(() -> {
            if (request.getRecvMsgOpt() != null) {
                deliveryPreferenceRepository.setReceiveOptions(
                        owners, request.getConversationId(), request.getRecvMsgOpt());
            }
            for (String userId : owners) {
                if (!fields.isEmpty()) {
                    stateRepository.updateFields(userId, request.getConversationId(), fields);
                }
                versionLogRepository.append(
                        userId,
                        request.getConversationId(),
                        ConversationVersionOperation.UPDATE);
                plan.addDetail(userId, request.getConversationId());
                plan.addConversationIdsUser(userId);
                if (request.getPinned() != null) {
                    plan.addPinnedUser(userId);
                }
                if (request.getRecvMsgOpt() != null) {
                    plan.addNotNotifyUser(userId);
                    plan.addNotReceiveConversation(request.getConversationId());
                }
            }
        });
        viewCache.evictAfterCommit(plan);
    }

    void deleteConversation(String ownerUserId, String conversationId) {
        if (isBlank(ownerUserId) || isBlank(conversationId)) {
            return;
        }
        ConversationViewCache.EvictPlan plan = new ConversationViewCache.EvictPlan();
        transactionExecutor.execute(() -> {
            stateRepository.delete(ownerUserId, conversationId);
            deliveryPreferenceRepository.remove(ownerUserId, conversationId);
            versionLogRepository.append(ownerUserId, conversationId, ConversationVersionOperation.DELETE);
            plan.addDetail(ownerUserId, conversationId);
            plan.addConversationIdsUser(ownerUserId);
            plan.addPinnedUser(ownerUserId);
            plan.addNotNotifyUser(ownerUserId);
            plan.addNotReceiveConversation(conversationId);
        });
        viewCache.evictAfterCommit(plan);
    }

    private void createParticipantConversation(UserConversation conversation, ConversationViewCache.EvictPlan plan) {
        UserConversation existing = stateRepository.findOne(
                conversation.getOwnerUserId(), conversation.getConversationId());
        if (existing != null) {
            return;
        }
        stateRepository.createIfAbsent(conversation);
        versionLogRepository.append(
                conversation.getOwnerUserId(),
                conversation.getConversationId(),
                ConversationVersionOperation.INSERT);
        plan.addDetail(conversation.getOwnerUserId(), conversation.getConversationId());
        plan.addConversationIdsUser(conversation.getOwnerUserId());
        plan.addNotReceiveConversation(conversation.getConversationId());
    }

    private UserConversation buildExplicitState(
            String ownerUserId,
            String conversationId,
            int conversationType,
            String targetId) {
        UserConversation state = new UserConversation();
        state.setOwnerUserId(ownerUserId);
        state.setConversationId(conversationId);
        state.setChatType(conversationType);
        state.setTargetId(targetId);
        return state;
    }

    private Map<String, Object> buildUpdateFields(SetConversationRequest request) {
        Map<String, Object> fields = new HashMap<>();
        if (request.getRecvMsgOpt() != null) {
            fields.put("receiveOpt", request.getRecvMsgOpt());
        }
        if (request.getPinned() != null) {
            fields.put("pinned", request.getPinned());
        }
        if (request.getAttachedInfo() != null) {
            fields.put("attachedInfo", request.getAttachedInfo());
        }
        return fields;
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
