package com.cheeseocean.im.postbook.postbox;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dto.conversation.ConversationIncrementalSyncResult;
import com.cheeseocean.im.common.api.dto.conversation.EnsureSingleConversationRequest;
import com.cheeseocean.im.common.api.dto.conversation.SetConversationRequest;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.postbook.service.permission.ConversationPermissionServiceImpl;
import com.cheeseocean.im.postbook.service.permission.MessageSendPermissionServiceImpl;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * 会话统一服务门面实现。
 *
 * <p>对外维持唯一 {@link ConversationService} Dubbo 契约，内部职责拆分为
 * {@link ConversationViewCache}（视图查询与缓存失效）、
 * {@link ConversationVersionSyncCoordinator}（版本增量/全量同步）与
 * {@link ConversationSettingsMutationService}（消息驱动补建、授权预检配置更新、删除与同步自愈）。</p>
 *
 * @author xxxcrel
 */
@Service
@DubboService(interfaceClass = ConversationService.class)
public class ConversationServiceImpl
        implements ConversationService, MessageSendPermissionServiceImpl.BatchConversationReceiveOptionReader {

    /** 同 owner 并发写晚提交宽限窗口；窗口内遇到版本空洞时保守停留在连续前缀，超时后强制全量收敛。 */
    static final long DEFAULT_LATE_COMMIT_GRACE_MILLIS = 5_000L;

    private final ConversationViewCache viewCache;
    private final ConversationVersionSyncCoordinator versionSyncCoordinator;
    private final ConversationSettingsMutationService settingsMutationService;

    @Autowired
    public ConversationServiceImpl(
            ConversationViewCache viewCache,
            ConversationSettingsMutationService settingsMutationService,
            UserConversationRepository stateRepository,
            ConversationVersionLogRepository versionLogRepository,
            ConversationPermissionServiceImpl accessPermissionService) {
        this(
                viewCache,
                settingsMutationService,
                stateRepository,
                versionLogRepository,
                accessPermissionService,
                System::currentTimeMillis,
                DEFAULT_LATE_COMMIT_GRACE_MILLIS);
    }

    ConversationServiceImpl(
            ConversationViewCache viewCache,
            ConversationSettingsMutationService settingsMutationService,
            UserConversationRepository stateRepository,
            ConversationVersionLogRepository versionLogRepository,
            ConversationPermissionServiceImpl accessPermissionService,
            LongSupplier clockMillis,
            long lateCommitGraceMillis) {
        this.viewCache = Objects.requireNonNull(viewCache, "viewCache");
        this.settingsMutationService = Objects.requireNonNull(settingsMutationService, "settingsMutationService");
        this.versionSyncCoordinator = new ConversationVersionSyncCoordinator(
                Objects.requireNonNull(stateRepository, "stateRepository"),
                Objects.requireNonNull(versionLogRepository, "versionLogRepository"),
                Objects.requireNonNull(accessPermissionService, "accessPermissionService"),
                this.viewCache,
                Objects.requireNonNull(clockMillis, "clockMillis"),
                lateCommitGraceMillis);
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
    public Map<UserConversationRepository.ConversationKey, Integer> getReceiveOptionsBatch(
            Collection<UserConversationRepository.ConversationKey> keys) {
        return viewCache.getReceiveOptionsBatch(keys);
    }

    @Override
    public List<String> getOfflinePushUserIds(String conversationId, List<String> candidateUserIds) {
        return viewCache.getOfflinePushUserIds(conversationId, candidateUserIds);
    }

    @Override
    public Set<String> ensureSingleChatConversations(List<EnsureSingleConversationRequest> requests) {
        return settingsMutationService.ensureSingleChatConversations(requests);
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
