package com.cheeseocean.im.authcenter.repository;

import com.cheeseocean.im.authcenter.config.AuthCenterConfig;
import com.cheeseocean.im.common.api.session.UserSecurityState;
import com.cheeseocean.im.common.core.business.repository.UserSecurityStateRepository;
import com.cheeseocean.im.common.core.store.rocksdb.RocksDbSupport;
import com.cheeseocean.im.common.core.store.session.UserSecurityStateStore;
import com.cheeseocean.im.common.core.store.session.rocksdb.RocksDbUserSecurityStateStore;
import com.cheeseocean.im.common.core.util.ObjectMapperFactory;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * R13 验收回归：验证安全缓存单调版本覆盖、并发慢回源与乱序写者不回退，以及故障不延长旧授权。
 */
class UserSecurityRepositoryMonotonicTest {

    @Test
    void staleLoaderMustNotOverwriteConcurrentBanWrite() throws Exception {
        RocksDbUserSecurityStateStore store = new RocksDbUserSecurityStateStore(
                new RocksDbSupport(Files.createTempDirectory("cheeseim-r13-stale-loader"),
                        ObjectMapperFactory.createDefaultMapper()));

        CountDownLatch readerEnteredMongo = new CountDownLatch(1);
        CountDownLatch allowReaderToFinish = new CountDownLatch(1);

        UserSecurityStateRepository mongoRepo = mock(UserSecurityStateRepository.class);
        when(mongoRepo.findByUserId("u1")).thenAnswer(invocation -> {
            readerEnteredMongo.countDown();
            assertThat(allowReaderToFinish.await(5, TimeUnit.SECONDS)).isTrue();
            return Optional.of(state("u1", 1L, false, 100L));
        });
        when(mongoRepo.setBanned("u1", true)).thenReturn(state("u1", 2L, true, 200L));

        UserSecurityRepository repository = new UserSecurityRepository(store, mongoRepo, new AuthCenterConfig());

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> slowRead = pool.submit(() -> repository.isBanned("u1"));
            assertThat(readerEnteredMongo.await(5, TimeUnit.SECONDS)).isTrue();

            repository.setBanned("u1", true);
            allowReaderToFinish.countDown();

            assertThat(slowRead.get(5, TimeUnit.SECONDS)).isTrue();
            UserSecurityState cached = store.findByUserId("u1");
            assertThat(cached).isNotNull();
            assertThat(cached.getTokenVersion()).isEqualTo(2L);
            assertThat(cached.isBanned()).isTrue();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void outOfOrderWritersMustNotOverwriteNewerSecurityVersion() throws Exception {
        RocksDbUserSecurityStateStore delegate = new RocksDbUserSecurityStateStore(
                new RocksDbSupport(Files.createTempDirectory("cheeseim-r13-out-of-order"),
                        ObjectMapperFactory.createDefaultMapper()));

        CountDownLatch v2EnteredPut = new CountDownLatch(1);
        CountDownLatch allowV2Put = new CountDownLatch(1);

        UserSecurityStateStore interceptingStore = new UserSecurityStateStore() {
            @Override
            public UserSecurityState findByUserId(String userId) {
                return delegate.findByUserId(userId);
            }

            @Override
            public UserSecurityState putIfNewer(UserSecurityState state, long ttlMs) {
                if (state.getTokenVersion() == 2L) {
                    v2EnteredPut.countDown();
                    try {
                        assertThat(allowV2Put.await(5, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                }
                return delegate.putIfNewer(state, ttlMs);
            }

            @Override
            public void evict(String userId) {
                delegate.evict(userId);
            }
        };

        UserSecurityStateRepository mongoRepo = mock(UserSecurityStateRepository.class);
        when(mongoRepo.bumpTokenVersion("u1")).thenReturn(state("u1", 2L, false, 200L));
        when(mongoRepo.setBanned("u1", true)).thenReturn(state("u1", 3L, true, 300L));

        UserSecurityRepository repository = new UserSecurityRepository(
                interceptingStore, mongoRepo, new AuthCenterConfig());

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Long> slowV2Writer = pool.submit(() -> repository.bumpTokenVersion("u1"));
            assertThat(v2EnteredPut.await(5, TimeUnit.SECONDS)).isTrue();

            repository.setBanned("u1", true);
            allowV2Put.countDown();

            assertThat(slowV2Writer.get(5, TimeUnit.SECONDS)).isEqualTo(2L);
            UserSecurityState cached = delegate.findByUserId("u1");
            assertThat(cached).isNotNull();
            assertThat(cached.getTokenVersion()).isEqualTo(3L);
            assertThat(cached.isBanned()).isTrue();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void storeWriteFailureOnBanMustEvictStaleAuthorizationAndPropagate() throws Exception {
        RocksDbUserSecurityStateStore delegate = new RocksDbUserSecurityStateStore(
                new RocksDbSupport(Files.createTempDirectory("cheeseim-r13-write-fail"),
                        ObjectMapperFactory.createDefaultMapper()));
        delegate.putIfNewer(state("u1", 1L, false, 100L), 60_000L);

        AtomicBoolean failNextPut = new AtomicBoolean(true);
        UserSecurityStateStore flakyStore = new UserSecurityStateStore() {
            @Override
            public UserSecurityState findByUserId(String userId) {
                return delegate.findByUserId(userId);
            }

            @Override
            public UserSecurityState putIfNewer(UserSecurityState state, long ttlMs) {
                if (failNextPut.compareAndSet(true, false)) {
                    throw new IllegalStateException("redis write timeout");
                }
                return delegate.putIfNewer(state, ttlMs);
            }

            @Override
            public void evict(String userId) {
                delegate.evict(userId);
            }
        };

        UserSecurityStateRepository mongoRepo = mock(UserSecurityStateRepository.class);
        when(mongoRepo.setBanned("u1", true)).thenReturn(state("u1", 2L, true, 200L));
        when(mongoRepo.findByUserId("u1")).thenReturn(Optional.of(state("u1", 2L, true, 200L)));

        UserSecurityRepository repository = new UserSecurityRepository(flakyStore, mongoRepo, new AuthCenterConfig());

        assertThatThrownBy(() -> repository.setBanned("u1", true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("redis write timeout");

        // 写失败后旧 v1 缓存已被兜底删除，后续读取回源 Mongo 看到最新封禁态。
        assertThat(delegate.findByUserId("u1")).isNull();
        assertThat(repository.isBanned("u1")).isTrue();
        assertThat(repository.tokenVersion("u1")).isEqualTo(2L);
    }

    @Test
    void storeReadFailureFallsBackToMongoAndFailsClosedIfMongoAlsoFails() {
        UserSecurityStateStore brokenStore = new UserSecurityStateStore() {
            @Override
            public UserSecurityState findByUserId(String userId) {
                throw new IllegalStateException("redis down");
            }

            @Override
            public UserSecurityState putIfNewer(UserSecurityState state, long ttlMs) {
                throw new IllegalStateException("redis down");
            }

            @Override
            public void evict(String userId) {
                throw new IllegalStateException("redis down");
            }
        };

        UserSecurityStateRepository mongoRepo = mock(UserSecurityStateRepository.class);
        when(mongoRepo.findByUserId("u1")).thenReturn(Optional.of(state("u1", 4L, true, 400L)));
        when(mongoRepo.findByUserId("u2")).thenThrow(new IllegalStateException("mongo down"));

        UserSecurityRepository repository = new UserSecurityRepository(brokenStore, mongoRepo, new AuthCenterConfig());

        assertThat(repository.isBanned("u1")).isTrue();
        assertThat(repository.tokenVersion("u1")).isEqualTo(4L);

        assertThatThrownBy(() -> repository.isBanned("u2"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("mongo down");
    }

    private static UserSecurityState state(String userId, long version, boolean banned, long updatedAt) {
        UserSecurityState state = new UserSecurityState();
        state.setUserId(userId);
        state.setTokenVersion(version);
        state.setBanned(banned);
        state.setUpdatedAt(updatedAt);
        return state;
    }
}
