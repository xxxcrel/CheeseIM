package com.cheeseocean.im.storage.mysql;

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
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.queue.dlt.DltRedriveAuditStore;
import com.cheeseocean.im.common.core.store.fanout.GroupFanoutJobStore;
import com.cheeseocean.im.storage.jdbc.business.JdbcStorageRetentionCleaner;
import com.cheeseocean.im.storage.jdbc.config.StorageJdbcRuntime;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import javax.sql.DataSource;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证 MySQL 业务存储自动装配、全量仓储注册与同库/拆库连接池复用策略。
 *
 * @author xxxcrel
 */
class BusinessMysqlAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    BusinessMysqlAutoConfiguration.class,
                    HistoryMysqlAutoConfiguration.class))
            .withBean(ObjectMapper.class, ObjectMapper::new);

    @Test
    void shouldNotActivateForDefaultMongoOrPostgres() {
        contextRunner.run(context -> {
            assertThat(context).doesNotHaveBean(UserRepository.class);
            assertThat(context).doesNotHaveBean(PersistenceTransactionExecutor.class);
            assertThat(context).doesNotHaveBean(BusinessMysqlAutoConfiguration.DATA_SOURCE_BEAN);
        });

        contextRunner
                .withPropertyValues("cheeseim.storage.type=postgres")
                .run(context -> assertThat(context).doesNotHaveBean(UserRepository.class));
    }

    @Test
    void shouldRegisterAllBusinessBeansAndShareDataSourceWithHistoryWhenHistoryUrlBlank() {
        String dbName = "mysql_all_" + UUID.randomUUID().toString().replace("-", "");
        contextRunner
                .withPropertyValues(
                        "cheeseim.storage.type=mysql",
                        "cheeseim.storage.mysql.url=jdbc:h2:mem:" + dbName
                                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
                        "cheeseim.storage.mysql.driver-class-name=org.h2.Driver",
                        "cheeseim.storage.mysql.username=sa",
                        "cheeseim.storage.mysql.password=",
                        "cheeseim.storage.mysql.schema-init-enabled=true")
                .run(context -> {
                    assertThat(context).hasSingleBean(PersistenceTransactionExecutor.class);
                    assertThat(context.getBean(PersistenceTransactionExecutor.class).isTransactionsEnabled()).isTrue();
                    assertThat(context).hasSingleBean(UserRepository.class);
                    assertThat(context).hasSingleBean(UserSecurityStateRepository.class);
                    assertThat(context).hasSingleBean(BlacklistRepository.class);
                    assertThat(context).hasSingleBean(FriendshipRepository.class);
                    assertThat(context).hasSingleBean(FriendRequestRepository.class);
                    assertThat(context).hasSingleBean(GroupRepository.class);
                    assertThat(context).hasSingleBean(GroupRequestRepository.class);
                    assertThat(context).hasSingleBean(ConversationSequenceRepository.class);
                    assertThat(context).hasSingleBean(DltRedriveAuditStore.class);
                    assertThat(context).hasSingleBean(GroupMemberRepository.class);
                    assertThat(context).hasSingleBean(GroupMemberEpochRepository.class);
                    assertThat(context).hasSingleBean(UserConversationRepository.class);
                    assertThat(context).hasSingleBean(ConversationDeliveryPreferenceRepository.class);
                    assertThat(context).hasSingleBean(UserConversationSyncPointRepository.class);
                    assertThat(context).hasSingleBean(DeviceConversationDeliveryRepository.class);
                    assertThat(context).hasSingleBean(GroupFanoutJobStore.class);
                    assertThat(context).hasSingleBean(ConversationVersionLogRepository.class);
                    assertThat(context).hasSingleBean(ConversationControlEventRepository.class);
                    assertThat(context).hasSingleBean(JdbcStorageRetentionCleaner.class);
                    assertThat(context).hasSingleBean(MessageHistoryRepository.class);

                    DataSource businessDs = context.getBean(
                            BusinessMysqlAutoConfiguration.DATA_SOURCE_BEAN, DataSource.class);
                    StorageJdbcRuntime historyRuntime = context.getBean(
                            HistoryMysqlAutoConfiguration.RUNTIME_BEAN, StorageJdbcRuntime.class);
                    assertThat(historyRuntime.dataSource()).isSameAs(businessDs);
                    assertThat(historyRuntime.isOwned()).isFalse();

                    assertThat(context.getBean(UserRepository.class).countAll()).isZero();
                    assertThat(context.getBean(MessageHistoryRepository.class)
                            .findRecentMessages("s:u1:u2", 10)).isEmpty();
                });
    }

    @Test
    void shouldCreateDedicatedHistoryDataSourceWhenHistoryUrlDiffers() {
        String bizDb = "mysql_split_biz_" + UUID.randomUUID().toString().replace("-", "");
        String histDb = "mysql_split_hist_" + UUID.randomUUID().toString().replace("-", "");
        contextRunner
                .withPropertyValues(
                        "cheeseim.storage.type=mysql",
                        "cheeseim.storage.mysql.url=jdbc:h2:mem:" + bizDb
                                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
                        "cheeseim.storage.mysql.history-url=jdbc:h2:mem:" + histDb
                                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
                        "cheeseim.storage.mysql.driver-class-name=org.h2.Driver",
                        "cheeseim.storage.mysql.username=sa",
                        "cheeseim.storage.mysql.password=",
                        "cheeseim.storage.mysql.schema-init-enabled=true")
                .run(context -> {
                    DataSource businessDs = context.getBean(
                            BusinessMysqlAutoConfiguration.DATA_SOURCE_BEAN, DataSource.class);
                    StorageJdbcRuntime historyRuntime = context.getBean(
                            HistoryMysqlAutoConfiguration.RUNTIME_BEAN, StorageJdbcRuntime.class);
                    assertThat(historyRuntime.dataSource()).isNotSameAs(businessDs);
                    assertThat(historyRuntime.isOwned()).isTrue();
                });
    }

    @Test
    void shouldSkipHistoryPoolWhenProcessOnlyEnablesBusinessDomain() {
        String bizDb = "mysql_biz_only_" + UUID.randomUUID().toString().replace("-", "");
        contextRunner
                .withPropertyValues(
                        "cheeseim.storage.type=mysql",
                        "cheeseim.storage.enabled-domains=business",
                        "cheeseim.storage.mysql.url=jdbc:h2:mem:" + bizDb
                                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
                        "cheeseim.storage.mysql.history.url=jdbc:mysql://unreachable-host:3306/unused",
                        "cheeseim.storage.mysql.driver-class-name=org.h2.Driver",
                        "cheeseim.storage.mysql.username=sa",
                        "cheeseim.storage.mysql.password=",
                        "cheeseim.storage.mysql.schema-init-enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(UserRepository.class);
                    assertThat(context).doesNotHaveBean(MessageHistoryRepository.class);
                    assertThat(context).doesNotHaveBean(HistoryMysqlAutoConfiguration.RUNTIME_BEAN);
                });
    }

    @Test
    void shouldFailFastWhenBusinessMysqlUrlIsMissing() {
        contextRunner
                .withPropertyValues("cheeseim.storage.type=mysql")
                .run(context -> assertThat(context).hasFailed());
    }
}
