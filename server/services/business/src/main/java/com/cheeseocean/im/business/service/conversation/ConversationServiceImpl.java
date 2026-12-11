package com.cheeseocean.im.business.service.conversation;

import com.cheeseocean.im.business.service.permission.ConversationPermissionServiceImpl;
import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dto.conversation.ConversationIncrementalSyncResult;
import com.cheeseocean.im.common.api.dto.conversation.SetConversationRequest;
import com.cheeseocean.im.common.core.business.repository.ConversationDeliveryPreferenceRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.common.core.business.transaction.PersistenceTransactionExecutor;
import com.cheeseocean.im.common.core.cache.CacheStore;
import com.cheeseocean.im.common.core.cache.PostCommitCacheInvalidator;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.function.LongSupplier;

/**
 * 会话统一服务门面实现。
 *
 * <p>对外维持唯一 {@link ConversationService} Dubbo 契约，内部职责拆分为
 * {@link ConversationViewCache}（视图查询与缓存失效）、
 * {@link ConversationVersionSyncCoordinator}（版本增量/全量同步）与
 * {@link ConversationSettingsMutationService}（创建、授权预检配置更新与删除）。</p>
 *
 * @author xxxcrel
 */
@Service
@DubboService
public class ConversationServiceImpl implements ConversationService {

    /** 同 owner 并发写晚提交宽限窗口；窗口内遇到版本空洞时保守停留在连续前缀，超时后强制全量收敛。 */
    static final long DEFAULT_LATE_COMMIT_GRACE_MILLIS = 5_000L;

    private final ConversationViewCache viewCache;
    private final ConversationVersionSyncCoordinator versionSyncCoordinator;
    private final ConversationSettingsMutationService settingsMutationService;

    @Autowired
    public ConversationServiceImpl(
            UserConversationRepository stateRepository,
            ConversationVersionLogRepository versionLogRepository,
            ConversationDeliveryPreferenceRepository deliveryPreferenceRepository,
            CacheStore cacheStore,
            ConversationPermissionServiceImpl accessPermissionService,
            PersistenceTransactionExecutor transactionExecutor,
            PostCommitCacheInvalidator cacheInvalidator) {
        this(stateRepository, versionLogRepository, deliveryPreferenceRepository, cacheStore,
                accessPermissionService, transactionExecutor, cacheInvalidator,
                System::currentTimeMillis, DEFAULT_LATE_COMMIT_GRACE_MILLIS);
    }

    public ConversationServiceImpl(
            UserConversationRepository stateRepository,
            ConversationVersionLogRepository versionLogRepository,
            ConversationDeliveryPreferenceRepository deliveryPreferenceRepository,
            CacheStore cacheStore,
            ConversationPermissionServiceImpl accessPermissionService) {
        this(stateRepository, versionLogRepository, deliveryPreferenceRepository, cacheStore,
                accessPermissionService, Runnable::run, PostCommitCacheInvalidator.manual(),
                System::currentTimeMillis, DEFAULT_LATE_COMMIT_GRACE_MILLIS);
    }

    ConversationServiceImpl(
            UserConversationRepository stateRepository,
            ConversationVersionLogRepository versionLogRepository,
            ConversationDeliveryPreferenceRepository deliveryPreferenceRepository,
            CacheStore cacheStore,
            ConversationPermissionServiceImpl accessPermissionService,
            PersistenceTransactionExecutor transactionExecutor,
            PostCommitCacheInvalidator cacheInvalidator,
            LongSupplier clockMillis,
            long lateCommitGraceMillis) {
        this.viewCache = new ConversationViewCache(
                stateRepository,
                deliveryPreferenceRepository,
                cacheStore,
                accessPermissionService,
                cacheInvalidator);
        this.versionSyncCoordinator = new ConversationVersionSyncCoordinator(
                stateRepository,
                versionLogRepository,
                accessPermissionService,
                viewCache,
                clockMillis,
                lateCommitGraceMillis);
        this.settingsMutationService = new ConversationSettingsMutationService(
                stateRepository,
                versionLogRepository,
                deliveryPreferenceRepository,
                accessPermissionService,
                transactionExecutor,
                viewCache);
    }

    @Override
    public UserConversation getConversation(String ownerUserId, String conversationId) {
        return viewCache.getConversation(ownerUserId, conversationId);
    }

    @Override
    public List<UserConversation> getConversations(String ownerUserId, List<String> conversationIds) {
        return viewCache.getConversations(ownerUserId, conversationIds);
    }

    @Override
    public List<UserConversation> getAllConversations(String ownerUserId) {
        return viewCache.getAllConversations(ownerUserId);
    }

    @Override
    public List<String> getConversationIds(String ownerUserId) {
        return viewCache.getConversationIds(ownerUserId);
    }

    @Override
    public long getConversationIdsHash(String ownerUserId) {
        return viewCache.getConversationIdsHash(ownerUserId);
    }

    @Override
    public List<String> getNotNotifyConversationIds(String ownerUserId) {
        return viewCache.getNotNotifyConversationIds(ownerUserId);
    }

    @Override
    public List<String> getPinnedConversationIds(String ownerUserId) {
        return viewCache.getPinnedConversationIds(ownerUserId);
    }

    @Override
    public ConversationIncrementalSyncResult syncConversations(
            String ownerUserId,
            String versionId,
            long version,
            long idHash) {
        return versionSyncCoordinator.syncConversations(ownerUserId, versionId, version, idHash);
    }

    @Override
    public int getReceiveOption(String ownerUserId, String conversationId) {
        return viewCache.getReceiveOption(ownerUserId, conversationId);
    }

    @Override
    public List<String> getOfflinePushUserIds(String conversationId, List<String> candidateUserIds) {
        return viewCache.getOfflinePushUserIds(conversationId, candidateUserIds);
    }

    @Override
    public void createSingleChatConversation(
            String senderId,
            String recvId,
            String conversationId,
            int conversationType) {
        settingsMutationService.createSingleChatConversation(senderId, recvId, conversationId, conversationType);
    }

    @Override
    public void createGroupChatConversations(String groupId, String conversationId, List<String> userIds) {
        settingsMutationService.createGroupChatConversations(groupId, conversationId, userIds);
    }

    @Override
    public void setConversations(List<String> userIds, SetConversationRequest request) {
        settingsMutationService.setConversations(userIds, request);
    }

    @Override
    public void deleteConversation(String ownerUserId, String conversationId) {
        settingsMutationService.deleteConversation(ownerUserId, conversationId);
    }
}
