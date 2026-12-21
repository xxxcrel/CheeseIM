package com.cheeseocean.im.common.core.storage;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 验证全局在线存储引擎解析与进程存储域声明语义。
 *
 * @author xxxcrel
 */
class StorageEngineTypeTest {

    @Test
    void resolveShouldUseGlobalStorageTypeAndDefaultToMongo() {
        MockEnvironment empty = new MockEnvironment();
        assertThat(StorageEngineType.resolve(empty)).isEqualTo(StorageEngineType.MONGO);
        assertThat(StorageEngineType.resolve(empty, StorageDomain.HISTORY)).isEqualTo(StorageEngineType.MONGO);
        assertThat(StorageEngineType.resolve(empty, StorageDomain.BUSINESS)).isEqualTo(StorageEngineType.MONGO);

        MockEnvironment globalPg = new MockEnvironment()
                .withProperty("cheeseim.storage.type", "postgres");
        assertThat(StorageEngineType.resolve(globalPg)).isEqualTo(StorageEngineType.POSTGRES);
        assertThat(StorageEngineType.resolve(globalPg, StorageDomain.HISTORY)).isEqualTo(StorageEngineType.POSTGRES);
        assertThat(StorageEngineType.resolve(globalPg, StorageDomain.BUSINESS)).isEqualTo(StorageEngineType.POSTGRES);

        MockEnvironment globalMysql = new MockEnvironment()
                .withProperty("cheeseim.storage.type", "mysql");
        assertThat(StorageEngineType.resolve(globalMysql)).isEqualTo(StorageEngineType.MYSQL);
    }

    @Test
    void enabledDomainsShouldRespectProcessDeclaration() {
        assertThat(StorageDomain.enabledDomains(new MockEnvironment()))
                .containsExactlyInAnyOrder(StorageDomain.BUSINESS, StorageDomain.HISTORY);

        MockEnvironment none = new MockEnvironment()
                .withProperty(StorageDomain.ENABLED_DOMAINS_PROPERTY, "none");
        assertThat(StorageDomain.enabledDomains(none)).isEmpty();
        assertThat(StorageDomain.hasAnyEnabled(none)).isFalse();

        MockEnvironment businessOnly = new MockEnvironment()
                .withProperty(StorageDomain.ENABLED_DOMAINS_PROPERTY, "business");
        assertThat(StorageDomain.isEnabled(businessOnly, StorageDomain.BUSINESS)).isTrue();
        assertThat(StorageDomain.isEnabled(businessOnly, StorageDomain.HISTORY)).isFalse();

        MockEnvironment invalidDomain = new MockEnvironment()
                .withProperty(StorageDomain.ENABLED_DOMAINS_PROPERTY, "business,analytics");
        assertThatThrownBy(() -> StorageDomain.enabledDomains(invalidDomain))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("analytics");
    }

    @Test
    void resolveShouldRejectUnsupportedEngineName() {
        MockEnvironment invalid = new MockEnvironment()
                .withProperty("cheeseim.storage.type", "oracle");
        assertThatThrownBy(() -> StorageEngineType.resolve(invalid, StorageDomain.HISTORY))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("oracle");
    }
}
