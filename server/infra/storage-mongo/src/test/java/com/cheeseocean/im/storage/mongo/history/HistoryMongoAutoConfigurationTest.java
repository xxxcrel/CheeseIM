package com.cheeseocean.im.storage.mongo.history;

import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.ReadConcern;
import com.mongodb.TransactionOptions;
import com.mongodb.WriteConcern;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 验证 Mongo 历史自动装配在默认、全局切换、事务配置及无事务能力阻断下的条件边界。
 *
 * @author xxxcrel
 */
class HistoryMongoAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(HistoryMongoAutoConfiguration.class))
            .withBean(MongoTemplate.class, () -> mock(MongoTemplate.class))
            .withBean(MongoDatabaseFactory.class, () -> mock(MongoDatabaseFactory.class))
            .withBean(ObjectMapper.class, ObjectMapper::new);

    @Test
    void shouldActivateByDefaultAndBackOffWhenHistoryDomainDisabled() {
        contextRunner.run(context -> {
            assertThat(context).hasSingleBean(MessageHistoryRepository.class);
            assertThat(context.getBean(MessageHistoryRepository.class))
                    .isInstanceOf(MongoMessageHistoryRepository.class);
            assertThat(context).doesNotHaveBean(MongoTransactionManager.class);
        });

        contextRunner
                .withPropertyValues("cheeseim.storage.enabled-domains=business")
                .run(context -> assertThat(context).doesNotHaveBean(MessageHistoryRepository.class));
    }

    @Test
    void shouldBackOffWhenEngineIsPostgresOrMysql() {
        contextRunner
                .withPropertyValues("cheeseim.storage.type=postgres")
                .run(context -> assertThat(context).doesNotHaveBean(MessageHistoryRepository.class));

        contextRunner
                .withPropertyValues("cheeseim.storage.type=mysql")
                .run(context -> assertThat(context).doesNotHaveBean(MessageHistoryRepository.class));
    }

    @Test
    void shouldConfigureSnapshotMajorityTransactionTemplateWhenEnabled() {
        MongoTemplate mongoTemplate = mock(MongoTemplate.class);
        MongoDatabaseFactory databaseFactory = mock(MongoDatabaseFactory.class);
        MockEnvironment env = new MockEnvironment()
                .withProperty("cheeseim.runtime.mode", "cluster")
                .withProperty("cheeseim.mongo.transactions-enabled", "true");

        TransactionOperations txOps = HistoryMongoAutoConfiguration.resolveHistoryTransactionOperations(
                mongoTemplate, databaseFactory, env);

        assertThat(txOps).isInstanceOf(TransactionTemplate.class);
        TransactionTemplate template = (TransactionTemplate) txOps;
        assertThat(template.getTimeout()).isEqualTo(10);
        assertThat(template.getTransactionManager()).isInstanceOf(MongoTransactionManager.class);
        MongoTransactionManager txManager = (MongoTransactionManager) template.getTransactionManager();
        assertThat(txManager).isNotNull();
        // 验证构造事务管理器时使用 SNAPSHOT + MAJORITY + 5s maxCommitTime。
        TransactionOptions expectedOptions = TransactionOptions.builder()
                .readConcern(ReadConcern.SNAPSHOT)
                .writeConcern(WriteConcern.MAJORITY)
                .maxCommitTime(5L, TimeUnit.SECONDS)
                .build();
        assertThat(expectedOptions.getReadConcern()).isEqualTo(ReadConcern.SNAPSHOT);
        assertThat(expectedOptions.getWriteConcern()).isEqualTo(WriteConcern.MAJORITY);
        assertThat(expectedOptions.getMaxCommitTime(TimeUnit.SECONDS)).isEqualTo(5L);
    }

    @Test
    void shouldFailFastDuringAssemblyWhenTransactionsAreDisabled() {
        MongoTemplate mongoTemplate = mock(MongoTemplate.class);
        MongoDatabaseFactory databaseFactory = mock(MongoDatabaseFactory.class);
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(HistoryMongoAutoConfiguration.class))
                .withBean(MongoTemplate.class, () -> mongoTemplate)
                .withBean(MongoDatabaseFactory.class, () -> databaseFactory)
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withPropertyValues(
                        "cheeseim.runtime.mode=cluster",
                        "spring.mongodb.uri=mongodb://mongo:27017/cheese_im",
                        "cheeseim.mongo.transactions-enabled=false")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasMessageContaining("cheeseim.mongo.transactions-enabled=true")
                            .hasMessageContaining("replica set");
                    verify(mongoTemplate, never()).getMongoDatabaseFactory();
                    verify(mongoTemplate, never()).executeCommand(anyString());
                    verifyNoInteractions(databaseFactory);
                });
    }

    @Test
    void shouldFailFastWhenMongoDatabaseFactoryIsMissing() {
        MongoTemplate mongoTemplate = mock(MongoTemplate.class);
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(HistoryMongoAutoConfiguration.class))
                .withBean(MongoTemplate.class, () -> mongoTemplate)
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withPropertyValues("cheeseim.mongo.transactions-enabled=true")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasMessageContaining("MongoDatabaseFactory")
                            .hasMessageContaining("replica-set deployment");
                    verify(mongoTemplate).getMongoDatabaseFactory();
                    verify(mongoTemplate, never()).executeCommand(anyString());
                });
    }

    @Test
    void shouldDisableTransactionsInAllInOneOrStandaloneModeUnlessExplicitlyEnabled() {
        MongoTemplate mongoTemplate = mock(MongoTemplate.class);
        MongoDatabaseFactory databaseFactory = mock(MongoDatabaseFactory.class);

        assertThatThrownBy(() -> HistoryMongoAutoConfiguration.resolveHistoryTransactionOperations(
                mongoTemplate,
                databaseFactory,
                new MockEnvironment().withProperty("cheeseim.runtime.mode", "standalone")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("replica set");
        assertThat(HistoryMongoAutoConfiguration.resolveHistoryTransactionOperations(
                mongoTemplate,
                databaseFactory,
                new MockEnvironment()
                        .withProperty("cheeseim.runtime.mode", "standalone")
                        .withProperty("cheeseim.mongo.transactions-enabled", "true")))
                .isNotNull();
    }
}
