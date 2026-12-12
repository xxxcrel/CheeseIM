package com.cheeseocean.im.common.core.storage;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 验证存储引擎配置解析优先级与非法值 fail-fast。
 *
 * @author xxxcrel
 */
class StorageEngineTypeTest {

    @Test
    void resolveShouldFollowDomainOverGlobalOverDefaultMongo() {
        MockEnvironment empty = new MockEnvironment();
        assertThat(StorageEngineType.resolve(empty, StorageDomain.HISTORY)).isEqualTo(StorageEngineType.MONGO);
        assertThat(StorageEngineType.resolve(empty, StorageDomain.BUSINESS)).isEqualTo(StorageEngineType.MONGO);

        MockEnvironment globalPg = new MockEnvironment()
                .withProperty("cheeseim.storage.type", "postgres");
        assertThat(StorageEngineType.resolve(globalPg, StorageDomain.HISTORY)).isEqualTo(StorageEngineType.POSTGRES);
        assertThat(StorageEngineType.resolve(globalPg, StorageDomain.BUSINESS)).isEqualTo(StorageEngineType.POSTGRES);

        MockEnvironment heterogeneous = new MockEnvironment()
                .withProperty("cheeseim.storage.type", "postgres")
                .withProperty("cheeseim.storage.history.type", "mysql");
        assertThat(StorageEngineType.resolve(heterogeneous, StorageDomain.HISTORY)).isEqualTo(StorageEngineType.MYSQL);
        assertThat(StorageEngineType.resolve(heterogeneous, StorageDomain.BUSINESS)).isEqualTo(StorageEngineType.POSTGRES);
    }

    @Test
    void resolveShouldRejectUnsupportedEngineName() {
        MockEnvironment invalid = new MockEnvironment()
                .withProperty("cheeseim.storage.history.type", "oracle");
        assertThatThrownBy(() -> StorageEngineType.resolve(invalid, StorageDomain.HISTORY))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("oracle");
    }
}
