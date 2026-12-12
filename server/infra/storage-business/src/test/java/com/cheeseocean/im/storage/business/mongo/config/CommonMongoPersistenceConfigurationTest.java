package com.cheeseocean.im.storage.business.mongo.config;

import com.cheeseocean.im.storage.business.mongo.impl.UserConversationSyncPointRepositoryImpl;
import com.cheeseocean.im.storage.business.mongo.impl.BlacklistRepositoryImpl;
import com.cheeseocean.im.storage.business.mongo.impl.FriendRequestRepositoryImpl;
import com.cheeseocean.im.storage.business.mongo.impl.FriendshipRepositoryImpl;
import com.cheeseocean.im.storage.business.mongo.impl.GroupRequestRepositoryImpl;
import com.cheeseocean.im.storage.business.mongo.impl.GroupMemberRepositoryImpl;
import com.cheeseocean.im.storage.business.mongo.impl.GroupRepositoryImpl;
import com.cheeseocean.im.storage.business.mongo.impl.UserConversationRepositoryImpl;
import com.cheeseocean.im.storage.business.mongo.impl.UserRepositoryImpl;
import com.cheeseocean.im.storage.business.mongo.impl.UserSecurityStateRepositoryImpl;
import com.cheeseocean.im.storage.business.mongo.transaction.MongoPersistenceTransactionExecutor;
import com.cheeseocean.im.common.core.business.repository.UserRepository;
import com.cheeseocean.im.common.core.business.transaction.PersistenceTransactionExecutor;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * @author xxxcrel
 */
class CommonMongoPersistenceConfigurationTest {

    @Test
    void configurationShouldRegisterSharedMongoPackagesOnly() {
        ComponentScan componentScan = CommonMongoPersistenceConfiguration.class.getAnnotation(ComponentScan.class);

        assertNotNull(componentScan);
        assertArrayEquals(new String[]{"com.cheeseocean.im.storage.business.mongo.impl"}, componentScan.basePackages());
    }

    @Test
    void configurationShouldNotExposeUnconditionalMongoTransactionManagerBean() {
        boolean exposesMongoTransactionManager = Arrays.stream(CommonMongoPersistenceConfiguration.class.getDeclaredMethods())
                .filter(method -> method.isAnnotationPresent(Bean.class))
                .anyMatch(method -> MongoTransactionManager.class.isAssignableFrom(method.getReturnType()));

        assertFalse(exposesMongoTransactionManager,
                "不得无条件向容器暴露 MongoTransactionManager，防止 @Transactional 旁路绕过统一开关");
    }

    @Test
    void standaloneAndAllInOneShouldDisableTransactionsWithoutTouchingMongoSession() {
        CommonMongoPersistenceConfiguration config = new CommonMongoPersistenceConfiguration();
        MongoDatabaseFactory factory = mock(MongoDatabaseFactory.class);

        MockEnvironment standaloneEnv = new MockEnvironment().withProperty("cheeseim.runtime.mode", "standalone");
        PersistenceTransactionExecutor standalone = config.persistenceTransactionExecutor(factory, standaloneEnv);
        assertFalse(standalone.isTransactionsEnabled());

        MockEnvironment allInOneEnv = new MockEnvironment().withProperty("cheeseim.runtime.mode", "all-in-one");
        PersistenceTransactionExecutor allInOne = config.persistenceTransactionExecutor(factory, allInOneEnv);
        assertFalse(allInOne.isTransactionsEnabled());

        AtomicInteger executed = new AtomicInteger();
        standalone.execute(executed::incrementAndGet);
        allInOne.execute(executed::incrementAndGet);
        assertEquals(2, executed.get());
        verifyNoInteractions(factory);
    }

    @Test
    void clusterModeAndExplicitPropertyShouldControlTransactionSwitch() {
        CommonMongoPersistenceConfiguration config = new CommonMongoPersistenceConfiguration();
        MongoDatabaseFactory factory = mock(MongoDatabaseFactory.class);

        MockEnvironment clusterEnv = new MockEnvironment().withProperty("cheeseim.runtime.mode", "cluster");
        assertTrue(config.persistenceTransactionExecutor(factory, clusterEnv).isTransactionsEnabled());

        MockEnvironment clusterDisabled = new MockEnvironment()
                .withProperty("cheeseim.runtime.mode", "cluster")
                .withProperty("cheeseim.mongo.transactions-enabled", "false");
        assertFalse(config.persistenceTransactionExecutor(factory, clusterDisabled).isTransactionsEnabled());

        MockEnvironment standaloneEnabled = new MockEnvironment()
                .withProperty("cheeseim.runtime.mode", "standalone")
                .withProperty("cheeseim.mongo.transactions-enabled", "true");
        assertTrue(config.persistenceTransactionExecutor(factory, standaloneEnabled).isTransactionsEnabled());
    }

    @Test
    void enabledExecutorShouldDelegateToTransactionTemplateAndPropagateRollbackFailure() {
        TransactionTemplate template = mock(TransactionTemplate.class);
        AtomicBoolean rollbackTriggered = new AtomicBoolean(false);
        doAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            java.util.function.Consumer<TransactionStatus> callback = invocation.getArgument(0);
            try {
                callback.accept(mock(TransactionStatus.class));
            } catch (RuntimeException ex) {
                rollbackTriggered.set(true);
                throw ex;
            }
            return null;
        }).when(template).executeWithoutResult(any());

        MongoPersistenceTransactionExecutor executor = new MongoPersistenceTransactionExecutor(template, true);
        assertTrue(executor.isTransactionsEnabled());
        assertThrows(IllegalStateException.class, () -> executor.execute(() -> {
            throw new IllegalStateException("second collection write failed");
        }));

        assertTrue(rollbackTriggered.get());
        verify(template).executeWithoutResult(any());
    }

    @Test
    void repositoryImplementationsShouldNotBeDirectlyDiscoverableWithoutEnablement() {
        assertNull(UserConversationSyncPointRepositoryImpl.class.getAnnotation(Repository.class));
        assertNull(BlacklistRepositoryImpl.class.getAnnotation(Repository.class));
        assertNull(FriendRequestRepositoryImpl.class.getAnnotation(Repository.class));
        assertNull(FriendshipRepositoryImpl.class.getAnnotation(Repository.class));
        assertNull(GroupRequestRepositoryImpl.class.getAnnotation(Repository.class));
        assertNull(GroupMemberRepositoryImpl.class.getAnnotation(Repository.class));
        assertNull(GroupRepositoryImpl.class.getAnnotation(Repository.class));
        assertNull(UserConversationRepositoryImpl.class.getAnnotation(Repository.class));
        assertNull(UserRepositoryImpl.class.getAnnotation(Repository.class));
        assertNull(UserSecurityStateRepositoryImpl.class.getAnnotation(Repository.class));
        assertNull(UserConversationSyncPointRepositoryImpl.class.getAnnotation(Repository.class));
    }

    @Test
    void shouldActivateForDefaultMongoAndBackOffForPostgresOrMysql() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(CommonMongoPersistenceConfiguration.class))
                .withBean(MongoTemplate.class, () -> mock(MongoTemplate.class))
                .withBean(MongoDatabaseFactory.class, () -> mock(MongoDatabaseFactory.class));

        runner.run(context -> {
            assertNotNull(context.getBean(UserRepository.class));
            assertNotNull(context.getBean(PersistenceTransactionExecutor.class));
        });

        runner.withPropertyValues("cheeseim.storage.type=postgres").run(context -> {
            assertTrue(context.getBeansOfType(UserRepository.class).isEmpty());
            assertTrue(context.getBeansOfType(PersistenceTransactionExecutor.class).isEmpty());
        });

        runner.withPropertyValues("cheeseim.storage.business.type=mysql").run(context -> {
            assertTrue(context.getBeansOfType(UserRepository.class).isEmpty());
            assertTrue(context.getBeansOfType(PersistenceTransactionExecutor.class).isEmpty());
        });

        runner.withPropertyValues("cheeseim.runtime.mode=cluster").run(context ->
                assertNotNull(context.getStartupFailure()));

        runner.withPropertyValues(
                        "cheeseim.runtime.mode=cluster",
                        "spring.mongodb.uri=mongodb://mongo:27017/cheese_im")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertNotNull(context.getBean("mongoBusinessStorageHealthProbe"));
                });
    }
}
