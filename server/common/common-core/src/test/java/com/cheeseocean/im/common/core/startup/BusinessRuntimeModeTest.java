package com.cheeseocean.im.common.core.startup;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BusinessRuntimeModeTest {

    @Test
    void rejectsLegacySplitModeWithMigrationHint() {
        MockEnvironment env = new MockEnvironment().withProperty("cheeseim.runtime.mode", "standalone");
        BusinessRuntimeMode.posthub(env);
        assertThatThrownBy(() -> BusinessRuntimeMode.service(env))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("standalone").hasMessageContaining("standard");
        env.setActiveProfiles("cluster");
        assertThatThrownBy(() -> BusinessRuntimeMode.posthub(env)).hasMessageContaining("cluster");
    }

    @ParameterizedTest
    @ValueSource(strings = {"standard", "cluster", "unknown"})
    void rejectsIncompatibleAssembly(String mode) {
        MockEnvironment env = new MockEnvironment().withProperty("cheeseim.runtime.mode", mode);
        assertThatThrownBy(() -> BusinessRuntimeMode.posthub(env)).hasMessageContaining("standalone");
        if ("standard".equals(mode)) {
            BusinessRuntimeMode.service(env);
        } else {
            assertThatThrownBy(() -> BusinessRuntimeMode.service(env)).hasMessageContaining("standard");
        }
        env.setActiveProfiles("cluster", "redis-sentinel");
        if ("cluster".equals(mode)) {
            BusinessRuntimeMode.service(env);
        } else {
            assertThatThrownBy(() -> BusinessRuntimeMode.service(env)).hasMessageContaining("cluster");
        }
    }
}
