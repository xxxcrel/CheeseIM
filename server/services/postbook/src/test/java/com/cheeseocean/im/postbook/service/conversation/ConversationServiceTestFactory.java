package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.core.business.repository.ConversationDeliveryPreferenceRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.business.transaction.PersistenceTransactionExecutor;
import com.cheeseocean.im.common.core.cache.CacheStore;
import com.cheeseocean.im.common.core.cache.PostCommitCacheInvalidator;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.postbook.service.permission.ConversationPermissionServiceImpl;

import java.util.function.LongSupplier;

/**
 * {@link ConversationServiceImpl} 测试装配辅助工厂。
 *
 * @author xxxcrel
 */
final class ConversationServiceTestFactory {

    private ConversationServiceTestFactory() {
    }

    static ConversationServiceImpl create(
            UserConversationRepository stateRepository,
            ConversationVersionLogRepository versionLogRepository,
            ConversationDeliveryPreferenceRepository deliveryPreferenceRepository,
            UserConversationSyncPointRepository syncPointRepository,
            GroupRepository groupRepository,
            ConversationStateStore conversationStateStore,
            CacheStore cacheStore,
            ConversationPermissionServiceImpl accessPermissionService,
            PersistenceTransactionExecutor transactionExecutor,
            PostCommitCacheInvalidator cacheInvalidator,
            LongSupplier clockMillis,
            long lateCommitGraceMillis) {
        ConversationViewCache viewCache = new ConversationViewCache(
                stateRepository,
                deliveryPreferenceRepository,
                cacheStore,
                accessPermissionService,
                cacheInvalidator);
        ConversationSettingsMutationService mutationService = new ConversationSettingsMutationService(
                stateRepository,
                versionLogRepository,
                deliveryPreferenceRepository,
                syncPointRepository,
                groupRepository,
                conversationStateStore,
                accessPermissionService,
                transactionExecutor,
                viewCache);
        return new ConversationServiceImpl(
                viewCache,
                mutationService,
                stateRepository,
                versionLogRepository,
                accessPermissionService,
                clockMillis,
                lateCommitGraceMillis);
    }
}
