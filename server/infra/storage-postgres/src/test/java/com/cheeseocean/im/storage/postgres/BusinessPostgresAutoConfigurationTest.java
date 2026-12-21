package com.cheeseocean.im.storage.postgres;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.MessageSource;
import com.cheeseocean.im.common.api.enums.MessageStatus;
import com.cheeseocean.im.common.api.enums.PlatformType;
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
import com.cheeseocean.im.common.core.history.HistoryCommitInput;
import com.cheeseocean.im.common.core.history.HistoryCommitResult;
import com.cheeseocean.im.common.core.history.HistoryCommitStatus;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.queue.dlt.DltRedriveAuditStore;
import com.cheeseocean.im.common.core.send.MessageSendFingerprint;
import com.cheeseocean.im.common.core.store.fanout.GroupFanoutJobStore;
import com.cheeseocean.im.common.core.store.sequence.conversation.ConversationSeqAllocator;
import com.cheeseocean.im.storage.jdbc.business.JdbcStorageRetentionCleaner;
import com.cheeseocean.im.storage.jdbc.config.BusinessJdbcContext;
import com.cheeseocean.im.storage.jdbc.config.StorageJdbcRuntime;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证 PostgreSQL 业务存储自动装配、全量仓储注册与同库/拆库连接池复用策略。
 *
 * @author xxxcrel
 */
class BusinessPostgresAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    BusinessPostgresAutoConfiguration.class,
                    HistoryPostgresAutoConfiguration.class))
            .withBean(ObjectMapper.class, ObjectMapper::new);

    @Test
    void shouldNotActivateForDefaultMongoOrMysql() {
        contextRunner.run(context -> {
            assertThat(context).doesNotHaveBean(UserRepository.class);
            assertThat(context).doesNotHaveBean(PersistenceTransactionExecutor.class);
            assertThat(context).doesNotHaveBean(BusinessPostgresAutoConfiguration.DATA_SOURCE_BEAN);
        });

        contextRunner
                .withPropertyValues("cheeseim.storage.type=mysql")
                .run(context -> assertThat(context).doesNotHaveBean(UserRepository.class));
    }

    @Test
    void shouldRegisterAllBusinessBeansAndShareDataSourceWithHistoryWhenHistoryUrlBlank() {
        String dbName = "pg_all_" + UUID.randomUUID().toString().replace("-", "");
        contextRunner
                .withPropertyValues(
                        "cheeseim.storage.type=postgres",
                        "cheeseim.storage.postgres.url=jdbc:h2:mem:" + dbName
                                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
                        "cheeseim.storage.postgres.driver-class-name=org.h2.Driver",
                        "cheeseim.storage.postgres.username=sa",
                        "cheeseim.storage.postgres.password=",
                        "cheeseim.storage.postgres.schema-init-enabled=true")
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
                    assertThat(context.getBean(JdbcStorageRetentionCleaner.class).hasHistoryRepository()).isTrue();
                    assertThat(context).hasSingleBean(MessageHistoryRepository.class);

                    DataSource businessDs = context.getBean(
                            BusinessPostgresAutoConfiguration.DATA_SOURCE_BEAN, DataSource.class);
                    StorageJdbcRuntime historyRuntime = context.getBean(
                            HistoryPostgresAutoConfiguration.RUNTIME_BEAN, StorageJdbcRuntime.class);
                    assertThat(historyRuntime.dataSource()).isSameAs(businessDs);
                    assertThat(historyRuntime.isOwned()).isFalse();

                    assertThat(context.getBean(UserRepository.class).countAll()).isZero();
                    assertThat(context.getBean(MessageHistoryRepository.class)
                            .findRecentMessages("s:u1:u2", 10)).isEmpty();
                });
    }

    @Test
    void shouldCreateDedicatedHistoryDataSourceWhenHistoryUrlDiffers() {
        String bizDb = "pg_split_biz_" + UUID.randomUUID().toString().replace("-", "");
        String histDb = "pg_split_hist_" + UUID.randomUUID().toString().replace("-", "");
        contextRunner
                .withPropertyValues(
                        "cheeseim.storage.type=postgres",
                        "cheeseim.storage.postgres.url=jdbc:h2:mem:" + bizDb
                                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
                        "cheeseim.storage.postgres.history.url=jdbc:h2:mem:" + histDb
                                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
                        "cheeseim.storage.postgres.driver-class-name=org.h2.Driver",
                        "cheeseim.storage.postgres.username=sa",
                        "cheeseim.storage.postgres.password=",
                        "cheeseim.storage.postgres.schema-init-enabled=true")
                .run(context -> {
                    DataSource businessDs = context.getBean(
                            BusinessPostgresAutoConfiguration.DATA_SOURCE_BEAN, DataSource.class);
                    StorageJdbcRuntime historyRuntime = context.getBean(
                            HistoryPostgresAutoConfiguration.RUNTIME_BEAN, StorageJdbcRuntime.class);
                    assertThat(historyRuntime.dataSource()).isNotSameAs(businessDs);
                    assertThat(historyRuntime.isOwned()).isTrue();

                    BusinessJdbcContext businessContext = context.getBean(BusinessJdbcContext.class);
                    Integer bizSeqTables = businessContext.jdbcTemplate().queryForObject(
                            "SELECT COUNT(*) FROM information_schema.tables WHERE lower(table_name) = 'im_conversation_sequence'",
                            Integer.class);
                    Integer histSeqTables = historyRuntime.jdbcTemplate().queryForObject(
                            "SELECT COUNT(*) FROM information_schema.tables WHERE lower(table_name) = 'im_conversation_sequence'",
                            Integer.class);
                    assertThat(bizSeqTables).isZero();
                    assertThat(histSeqTables).isEqualTo(1);

                    MessageHistoryRepository historyRepo = context.getBean(MessageHistoryRepository.class);
                    ConversationSequenceRepository seqRepo = context.getBean(ConversationSequenceRepository.class);
                    Message msg = new Message();
                    msg.setSenderId("u1");
                    msg.setReceiverId("u2");
                    msg.setClientMsgId("c-split-1");
                    msg.setChatType(ChatType.PRIVATE);
                    msg.setContentType(ContentType.TEXT);
                    msg.setContent("split".getBytes(StandardCharsets.UTF_8));
                    msg.setSendTime(1_000L);
                    msg.setCreateTime(1_000L);
                    msg.setStatus(MessageStatus.ACCEPTED);
                    msg.setPlatformType(PlatformType.OSX);
                    msg.setSource(MessageSource.USER);
                    String fp = MessageSendFingerprint.payload(msg);
                    List<HistoryCommitResult> committed = historyRepo.commitBatch(
                            List.of(new HistoryCommitInput(0, "s:u1:u2", fp, msg, 0L, false)));
                    assertThat(committed).hasSize(1);
                    assertThat(committed.get(0).status()).isEqualTo(HistoryCommitStatus.NEWLY_COMMITTED);
                    assertThat(committed.get(0).seq()).isEqualTo(1L);
                    assertThat(historyRepo.findCommittedMaxSeq("s:u1:u2")).isEqualTo(1L);
                    assertThat(seqRepo.getMaxSeq("s:u1:u2")).isEqualTo(1L);
                    assertThat(context.getBean(JdbcStorageRetentionCleaner.class).hasHistoryRepository()).isTrue();
                });
    }

    @Test
    void shouldSkipHistoryPoolWhenProcessOnlyEnablesBusinessDomain() {
        String bizDb = "pg_biz_only_" + UUID.randomUUID().toString().replace("-", "");
        contextRunner
                .withPropertyValues(
                        "cheeseim.storage.type=postgres",
                        "cheeseim.storage.enabled-domains=business",
                        "cheeseim.storage.postgres.url=jdbc:h2:mem:" + bizDb
                                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
                        "cheeseim.storage.postgres.history.url=jdbc:postgresql://unreachable-host:5432/unused",
                        "cheeseim.storage.postgres.driver-class-name=org.h2.Driver",
                        "cheeseim.storage.postgres.username=sa",
                        "cheeseim.storage.postgres.password=",
                        "cheeseim.storage.postgres.schema-init-enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(UserRepository.class);
                    assertThat(context).doesNotHaveBean(MessageHistoryRepository.class);
                    assertThat(context).doesNotHaveBean(ConversationSequenceRepository.class);
                    assertThat(context).doesNotHaveBean(ConversationSeqAllocator.class);
                    assertThat(context).doesNotHaveBean(HistoryPostgresAutoConfiguration.RUNTIME_BEAN);
                    assertThat(context.getBean(JdbcStorageRetentionCleaner.class).hasHistoryRepository()).isFalse();
                });
    }

    @Test
    void shouldFailFastWhenBusinessPostgresUrlIsMissing() {
        contextRunner
                .withPropertyValues("cheeseim.storage.type=postgres")
                .run(context -> assertThat(context).hasFailed());
    }
}
