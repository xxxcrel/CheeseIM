package com.cheeseocean.im.storage.jdbc.config;

import com.cheeseocean.im.common.core.business.repository.BlacklistRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationDeliveryPreferenceRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationSequenceRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.business.repository.DeviceConversationDeliveryRepository;
import com.cheeseocean.im.common.core.business.repository.FriendRequestRepository;
import com.cheeseocean.im.common.core.business.repository.FriendshipRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import com.cheeseocean.im.common.core.business.repository.GroupRequestRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.business.repository.UserRepository;
import com.cheeseocean.im.common.core.business.repository.UserSecurityStateRepository;
import com.cheeseocean.im.common.core.business.transaction.PersistenceTransactionExecutor;
import com.cheeseocean.im.common.core.queue.dlt.DltRedriveAuditStore;
import com.cheeseocean.im.common.core.store.fanout.GroupFanoutJobStore;
import com.cheeseocean.im.storage.jdbc.business.JdbcBlacklistRepository;
import com.cheeseocean.im.storage.jdbc.business.JdbcConversationControlEventRepository;
import com.cheeseocean.im.storage.jdbc.business.JdbcConversationDeliveryPreferenceRepository;
import com.cheeseocean.im.storage.jdbc.business.JdbcConversationSequenceRepository;
import com.cheeseocean.im.storage.jdbc.business.JdbcConversationVersionLogRepository;
import com.cheeseocean.im.storage.jdbc.business.JdbcDeviceConversationDeliveryRepository;
import com.cheeseocean.im.storage.jdbc.business.JdbcDltRedriveAuditStore;
import com.cheeseocean.im.storage.jdbc.business.JdbcFriendRequestRepository;
import com.cheeseocean.im.storage.jdbc.business.JdbcFriendshipRepository;
import com.cheeseocean.im.storage.jdbc.business.JdbcGroupFanoutJobStore;
import com.cheeseocean.im.storage.jdbc.business.JdbcGroupMemberEpochRepository;
import com.cheeseocean.im.storage.jdbc.business.JdbcGroupMemberRepository;
import com.cheeseocean.im.storage.jdbc.business.JdbcGroupRepository;
import com.cheeseocean.im.storage.jdbc.business.JdbcGroupRequestRepository;
import com.cheeseocean.im.storage.jdbc.business.JdbcStorageRetentionCleaner;
import com.cheeseocean.im.storage.jdbc.business.JdbcStorageRetentionScheduler;
import com.cheeseocean.im.storage.jdbc.business.JdbcUserConversationRepository;
import com.cheeseocean.im.storage.jdbc.business.JdbcUserConversationSyncPointRepository;
import com.cheeseocean.im.storage.jdbc.business.JdbcUserRepository;
import com.cheeseocean.im.storage.jdbc.business.JdbcUserSecurityStateRepository;
import com.cheeseocean.im.storage.jdbc.transaction.JdbcPersistenceTransactionExecutor;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * 关系型业务域共享仓储与事务执行器装配，由具体方言自动装配类显式 {@code @Import} 引入。
 *
 * @author xxxcrel
 */
@Configuration(proxyBeanMethods = false)
public class JdbcBusinessRepositoryConfiguration {

    private static final long DEFAULT_COMPLETED_RETENTION_SECONDS = 691_200L;

    @Bean
    @ConditionalOnMissingBean(PersistenceTransactionExecutor.class)
    public PersistenceTransactionExecutor jdbcPersistenceTransactionExecutor(BusinessJdbcContext context) {
        return new JdbcPersistenceTransactionExecutor(context.transactionTemplate());
    }

    @Bean
    @ConditionalOnMissingBean(UserRepository.class)
    public UserRepository jdbcUserRepository(BusinessJdbcContext context) {
        return new JdbcUserRepository(context.jdbcTemplate(), context.dialect());
    }

    @Bean
    @ConditionalOnMissingBean(UserSecurityStateRepository.class)
    public UserSecurityStateRepository jdbcUserSecurityStateRepository(BusinessJdbcContext context) {
        return new JdbcUserSecurityStateRepository(
                context.jdbcTemplate(),
                context.transactionTemplate(),
                context.dialect());
    }

    @Bean
    @ConditionalOnMissingBean(BlacklistRepository.class)
    public BlacklistRepository jdbcBlacklistRepository(BusinessJdbcContext context) {
        return new JdbcBlacklistRepository(context.jdbcTemplate(), context.dialect());
    }

    @Bean
    @ConditionalOnMissingBean(FriendshipRepository.class)
    public FriendshipRepository jdbcFriendshipRepository(BusinessJdbcContext context) {
        return new JdbcFriendshipRepository(context.jdbcTemplate(), context.dialect());
    }

    @Bean
    @ConditionalOnMissingBean(FriendRequestRepository.class)
    public FriendRequestRepository jdbcFriendRequestRepository(BusinessJdbcContext context) {
        return new JdbcFriendRequestRepository(context.jdbcTemplate(), context.dialect());
    }

    @Bean
    @ConditionalOnMissingBean(GroupRepository.class)
    public GroupRepository jdbcGroupRepository(BusinessJdbcContext context) {
        return new JdbcGroupRepository(
                context.jdbcTemplate(),
                context.transactionTemplate(),
                context.dialect());
    }

    @Bean
    @ConditionalOnMissingBean(GroupRequestRepository.class)
    public GroupRequestRepository jdbcGroupRequestRepository(BusinessJdbcContext context) {
        return new JdbcGroupRequestRepository(context.jdbcTemplate(), context.dialect());
    }

    @Bean
    @ConditionalOnMissingBean(ConversationSequenceRepository.class)
    public ConversationSequenceRepository jdbcConversationSequenceRepository(BusinessJdbcContext context) {
        return new JdbcConversationSequenceRepository(
                context.jdbcTemplate(),
                context.transactionTemplate(),
                context.dialect());
    }

    @Bean
    @ConditionalOnMissingBean(DltRedriveAuditStore.class)
    public DltRedriveAuditStore jdbcDltRedriveAuditStore(BusinessJdbcContext context) {
        return new JdbcDltRedriveAuditStore(
                context.jdbcTemplate(),
                context.transactionTemplate(),
                context.dialect());
    }

    @Bean
    @ConditionalOnMissingBean(GroupMemberRepository.class)
    public GroupMemberRepository jdbcGroupMemberRepository(BusinessJdbcContext context) {
        return new JdbcGroupMemberRepository(context.jdbcTemplate(), context.dialect());
    }

    @Bean
    @ConditionalOnMissingBean(GroupMemberEpochRepository.class)
    public GroupMemberEpochRepository jdbcGroupMemberEpochRepository(BusinessJdbcContext context) {
        return new JdbcGroupMemberEpochRepository(context.jdbcTemplate(), context.dialect());
    }

    @Bean
    @ConditionalOnMissingBean(UserConversationRepository.class)
    public UserConversationRepository jdbcUserConversationRepository(BusinessJdbcContext context) {
        return new JdbcUserConversationRepository(context.jdbcTemplate(), context.dialect());
    }

    @Bean
    @ConditionalOnMissingBean(ConversationDeliveryPreferenceRepository.class)
    public ConversationDeliveryPreferenceRepository jdbcConversationDeliveryPreferenceRepository(
            BusinessJdbcContext context) {
        return new JdbcConversationDeliveryPreferenceRepository(context.jdbcTemplate(), context.dialect());
    }

    @Bean
    @ConditionalOnMissingBean(UserConversationSyncPointRepository.class)
    public UserConversationSyncPointRepository jdbcUserConversationSyncPointRepository(BusinessJdbcContext context) {
        return new JdbcUserConversationSyncPointRepository(
                context.jdbcTemplate(),
                context.transactionTemplate(),
                context.dialect());
    }

    @Bean
    @ConditionalOnMissingBean(DeviceConversationDeliveryRepository.class)
    public DeviceConversationDeliveryRepository jdbcDeviceConversationDeliveryRepository(BusinessJdbcContext context) {
        return new JdbcDeviceConversationDeliveryRepository(
                context.jdbcTemplate(),
                context.transactionTemplate(),
                context.dialect());
    }

    @Bean
    @ConditionalOnMissingBean(GroupFanoutJobStore.class)
    public JdbcGroupFanoutJobStore jdbcGroupFanoutJobStore(
            BusinessJdbcContext context,
            Environment environment) {
        long retentionSeconds = environment.getProperty(
                "cheeseim.delivery.group-fanout.completed-retention-seconds",
                Long.class,
                DEFAULT_COMPLETED_RETENTION_SECONDS);
        return new JdbcGroupFanoutJobStore(
                context.jdbcTemplate(),
                context.transactionTemplate(),
                context.dialect(),
                retentionSeconds);
    }

    @Bean
    @ConditionalOnMissingBean(ConversationVersionLogRepository.class)
    public JdbcConversationVersionLogRepository jdbcConversationVersionLogRepository(BusinessJdbcContext context) {
        return new JdbcConversationVersionLogRepository(
                context.jdbcTemplate(),
                context.transactionTemplate(),
                context.dialect());
    }

    @Bean
    @ConditionalOnMissingBean(ConversationControlEventRepository.class)
    public JdbcConversationControlEventRepository jdbcConversationControlEventRepository(BusinessJdbcContext context) {
        return new JdbcConversationControlEventRepository(
                context.jdbcTemplate(),
                context.transactionTemplate(),
                context.dialect());
    }

    @Bean
    @ConditionalOnMissingBean(JdbcStorageRetentionCleaner.class)
    public JdbcStorageRetentionCleaner jdbcStorageRetentionCleaner(
            ObjectProvider<JdbcGroupFanoutJobStore> groupFanoutJobStore,
            ObjectProvider<JdbcConversationVersionLogRepository> versionLogRepository,
            ObjectProvider<JdbcConversationControlEventRepository> controlEventRepository) {
        return new JdbcStorageRetentionCleaner(
                groupFanoutJobStore.getIfAvailable(),
                versionLogRepository.getIfAvailable(),
                controlEventRepository.getIfAvailable());
    }

    @Bean
    @ConditionalOnMissingBean(JdbcStorageRetentionScheduler.class)
    public JdbcStorageRetentionScheduler jdbcStorageRetentionScheduler(
            JdbcStorageRetentionCleaner cleaner,
            ObjectProvider<MeterRegistry> meterRegistry,
            Environment environment) {
        boolean enabled = environment.getProperty(
                "cheeseim.storage.retention.enabled", Boolean.class, Boolean.TRUE);
        long intervalMs = environment.getProperty(
                "cheeseim.storage.retention.interval-ms", Long.class, 60_000L);
        int batchSize = environment.getProperty(
                "cheeseim.storage.retention.batch-size", Integer.class, JdbcStorageRetentionCleaner.DEFAULT_BATCH_SIZE);
        long maxDurationMs = environment.getProperty(
                "cheeseim.storage.retention.max-duration-ms",
                Long.class,
                JdbcStorageRetentionCleaner.DEFAULT_MAX_DURATION_MILLIS);
        long versionLogDays = environment.getProperty(
                "cheeseim.storage.retention.version-log-days", Long.class, 180L);
        long versionLogRetentionMillis = Math.max(1L, versionLogDays) * 86_400_000L;
        return new JdbcStorageRetentionScheduler(
                cleaner,
                meterRegistry.getIfAvailable(),
                enabled,
                intervalMs,
                batchSize,
                maxDurationMs,
                versionLogRetentionMillis);
    }
}
