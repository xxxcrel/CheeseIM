package com.cheeseocean.im.common.core.store.session.rocksdb;

import com.cheeseocean.im.common.api.session.UserSecurityState;
import com.cheeseocean.im.common.core.store.rocksdb.RocksDbSupport;
import com.cheeseocean.im.common.core.util.ObjectMapperFactory;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;

import static org.assertj.core.api.Assertions.assertThat;

class RocksDbUserSecurityStateStoreTest {

    @Test
    void putIfNewerShouldRejectOlderVersionAndKeepMonotonicOrder() throws Exception {
        RocksDbSupport support = new RocksDbSupport(
                Files.createTempDirectory("cheeseim-security-test"),
                ObjectMapperFactory.createDefaultMapper());
        RocksDbUserSecurityStateStore store = new RocksDbUserSecurityStateStore(support);

        UserSecurityState v2 = state("u1", 2L, true, 200L);
        UserSecurityState v1 = state("u1", 1L, false, 100L);
        UserSecurityState v2OlderTs = state("u1", 2L, false, 150L);
        UserSecurityState v2NewerTs = state("u1", 2L, true, 250L);
        UserSecurityState v3 = state("u1", 3L, false, 180L);

        assertThat(store.putIfNewer(v2, 60_000L).getTokenVersion()).isEqualTo(2L);

        UserSecurityState afterStale = store.putIfNewer(v1, 60_000L);
        assertThat(afterStale.getTokenVersion()).isEqualTo(2L);
        assertThat(afterStale.isBanned()).isTrue();

        UserSecurityState afterOlderTs = store.putIfNewer(v2OlderTs, 60_000L);
        assertThat(afterOlderTs.isBanned()).isTrue();
        assertThat(afterOlderTs.getUpdatedAt()).isEqualTo(200L);

        UserSecurityState afterNewerTs = store.putIfNewer(v2NewerTs, 60_000L);
        assertThat(afterNewerTs.getUpdatedAt()).isEqualTo(250L);

        UserSecurityState afterV3 = store.putIfNewer(v3, 60_000L);
        assertThat(afterV3.getTokenVersion()).isEqualTo(3L);
        assertThat(afterV3.isBanned()).isFalse();

        store.evict("u1");
        assertThat(store.findByUserId("u1")).isNull();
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
